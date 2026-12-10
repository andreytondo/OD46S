package br.edu.utfpr.dainf.service;

import br.edu.utfpr.dainf.annotation.TransactsInventory;
import br.edu.utfpr.dainf.enums.InventoryTransactionType;
import br.edu.utfpr.dainf.exception.WarnException;
import br.edu.utfpr.dainf.model.*;
import br.edu.utfpr.dainf.repository.IssueRepository;
import br.edu.utfpr.dainf.repository.ReturnRepository;
import br.edu.utfpr.dainf.shared.CrudService;
import br.edu.utfpr.dainf.shared.ItemListValidator;
import jakarta.transaction.Transactional;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Service
public class ReturnService extends CrudService<Long, Return, ReturnRepository> {

    private final InventoryDiffService inventoryDiffService;
    private final IssueRepository issueRepository;
    private final IssueService issueService;
    private final UserService userService;
    private final LoanService loanService;

    public ReturnService(InventoryDiffService inventoryDiffService, IssueRepository issueRepository, IssueService issueService, UserService userService, LoanService loanService) {
        this.inventoryDiffService = inventoryDiffService;
        this.issueRepository = issueRepository;
        this.issueService = issueService;
        this.userService = userService;
        this.loanService = loanService;
    }

    @Override
    public JpaSpecificationExecutor<Return> getSpecExecutor() {
        return repository;
    }

    @Override
    @Transactional
    @TransactsInventory(type = InventoryTransactionType.RETURN)
    public Return save(Return entity) {
        ItemListValidator.validateNoDuplicates(entity.getItems(), i -> i.getItem().getId());

        Return existing = entity.getId() != null ? repository.findById(entity.getId()).orElse(null) : null;
        // Cópias: o merge abaixo sobrescreve as instâncias gerenciadas com as quantidades novas,
        // e o estoque precisa da diferença em relação às antigas.
        List<ReturnItem> oldItems = existing != null
                ? existing.getItems().stream().map(this::snapshot).toList()
                : List.of();
        inventoryDiffService.validateChanges(oldItems, entity.getItems());

        Loan loan = resolveLoan(entity);
        if (existing != null && !existing.getLoan().getId().equals(loan.getId())) {
            throw new WarnException("Não é possível alterar o empréstimo de uma devolução existente.");
        }
        entity.setLoan(loan);
        syncObservation(entity, loan);
        validateReturnQuantities(entity, loan);

        if (entity.getItems() != null) {
            for (ReturnItem item : entity.getItems()) {
                item.setAReturn(entity);
            }
        }

        Return saved = super.save(entity);

        if (saved.getItems() != null) {
            inventoryDiffService.applyDiff(saved.getId(), oldItems, saved.getItems(), InventoryTransactionType.RETURN);
            createIssue(saved);
        }

        if (saved.getLoan() != null) {
            loanService.refreshStatus(saved.getLoan());
        }
        return saved;
    }

    @Override
    @Transactional
    public void deleteById(Long id) {
        repository.findById(id).ifPresent(entity -> {
            inventoryDiffService.validateChanges(entity.getItems(), List.of());
            repository.delete(entity);
        });
    }

    public Return findByLoanId(Long loanId) {
        return repository.findByLoanId(loanId);
    }

    /**
     * A observação é uma só para empréstimo, devolução e saída, e mora no empréstimo.
     * Nulo mantém a atual; texto em branco apaga.
     */
    private void syncObservation(Return entity, Loan loan) {
        String observation = entity.getObservation();
        if (observation != null) {
            loan.setObservation(observation.isBlank() ? null : observation);
        }
        entity.setObservation(loan.getObservation());
    }

    private ReturnItem snapshot(ReturnItem source) {
        ReturnItem copy = new ReturnItem();
        copy.setId(source.getId());
        copy.setItem(source.getItem());
        copy.setQuantityReturned(source.getQuantityReturned());
        copy.setQuantityIssued(source.getQuantityIssued());
        return copy;
    }

    /** Mantém a saída derivada da devolução, que só existe se houver quantidade baixada. */
    private void createIssue(Return entity) {
        Issue issue = findIssue(entity);
        List<ReturnItem> issued = entity.getItems().stream()
                .filter(i -> i.getQuantityIssued() != null && i.getQuantityIssued().signum() > 0)
                .toList();
        if (issued.isEmpty()) {
            if (issue.getId() != null) {
                issueRepository.delete(issue);
            }
            return;
        }

        issue.setLoan(entity.getLoan());
        issue.setDate(Instant.now());
        issue.setUser(userService.getCurrentUser());
        issue.setObservation(Issue.observationFor(entity.getLoan()));

        List<IssueItem> items = issue.getItems();
        if (items == null) {
            items = new ArrayList<>();
            issue.setItems(items);
        } else {
            items.clear();
        }

        for (ReturnItem item : issued) {
            IssueItem issueItem = new IssueItem();
            issueItem.setItem(item.getItem());
            issueItem.setQuantity(item.getQuantityIssued());
            items.add(issueItem);
        }

        issue.setItems(items);
        issueService.save(issue, false);
    }

    private Issue findIssue(Return entity) {
        return Optional.ofNullable(entity.getLoan())
                .flatMap(issueRepository::findByLoan)
                .orElse(new Issue());
    }

    private void validateReturnQuantities(Return entity, Loan loan) {
        if (entity.getItems() == null || loan.getItems() == null) return;

        for (ReturnItem returnItem : entity.getItems()) {
            if (returnItem.getItem() == null) continue;

            LoanItem loanItem = loan.getItems().stream()
                    .filter(li -> li.getItem() != null && li.getItem().getId().equals(returnItem.getItem().getId()))
                    .findFirst()
                    .orElse(null);
            if (loanItem == null) continue;

            BigDecimal returned = returnItem.getQuantityReturned() != null ? returnItem.getQuantityReturned() : BigDecimal.ZERO;
            BigDecimal issued = returnItem.getQuantityIssued() != null ? returnItem.getQuantityIssued() : BigDecimal.ZERO;
            BigDecimal total = returned.add(issued);

            if (total.compareTo(loanItem.getQuantity()) > 0) {
                throw new WarnException(String.format(
                        "A quantidade devolvida/emitida do item '%s' excede a quantidade emprestada (%s).",
                        loanItem.getItem().getName(), loanItem.getQuantity()));
            }
        }
    }

    private Loan resolveLoan(Return entity) {
        Loan loan = Optional.ofNullable(entity.getLoan())
                .orElseThrow(() -> new WarnException("É necessário informar um empréstimo."));

        if (loan.getId() == null) {
            throw new WarnException("É necessário informar um empréstimo.");
        }

        return loanService.findById(loan.getId())
                .orElseThrow(() -> new WarnException("Empréstimo não encontrado."));
    }
}
