package br.edu.utfpr.dainf.service;

import br.edu.utfpr.dainf.annotation.TransactsInventory;
import br.edu.utfpr.dainf.enums.InventoryTransactionType;
import br.edu.utfpr.dainf.enums.LoanStatus;
import br.edu.utfpr.dainf.enums.UserRole;
import br.edu.utfpr.dainf.event.LoanCompletedEvent;
import br.edu.utfpr.dainf.event.LoanCreatedEvent;
import br.edu.utfpr.dainf.event.LoanOverdueEvent;
import br.edu.utfpr.dainf.exception.WarnException;
import br.edu.utfpr.dainf.dto.PendingItemDTO;
import br.edu.utfpr.dainf.model.Issue;
import br.edu.utfpr.dainf.model.Loan;
import br.edu.utfpr.dainf.model.LoanItem;
import br.edu.utfpr.dainf.model.Solicitation;
import br.edu.utfpr.dainf.model.User;
import br.edu.utfpr.dainf.repository.IssueRepository;
import br.edu.utfpr.dainf.repository.LoanRepository;
import br.edu.utfpr.dainf.repository.ReturnRepository;
import br.edu.utfpr.dainf.search.request.SearchRequest;
import br.edu.utfpr.dainf.search.request.filter.SearchFilter;
import br.edu.utfpr.dainf.shared.CrudService;
import br.edu.utfpr.dainf.shared.ItemListValidator;
import jakarta.transaction.Transactional;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Service
public class LoanService extends CrudService<Long, Loan, LoanRepository> {

    private static final ZoneId LOAN_ZONE = ZoneId.of("America/Sao_Paulo");

    private final InventoryDiffService inventoryDiffService;
    private final UserService userService;
    private final ReturnRepository returnRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final IssueRepository issueRepository;

    public LoanService(InventoryDiffService inventoryDiffService, ReturnRepository returnRepository, UserService userService, ApplicationEventPublisher eventPublisher, IssueRepository issueRepository) {
        this.issueRepository = issueRepository;
        this.inventoryDiffService = inventoryDiffService;
        this.returnRepository = returnRepository;
        this.userService = userService;
        this.eventPublisher = eventPublisher;
    }

    @Override
    public JpaSpecificationExecutor<Loan> getSpecExecutor() {
        return repository;
    }

    @Override
    public Page<Loan> search(SearchRequest request) {
        User currentUser = userService.getCurrentUser();

        boolean isRestricted = !currentUser.getRole().name().equals(UserRole.ADMIN) &&
                !currentUser.getRole().name().equals(UserRole.LAB_TECHNICIAN);

        if (isRestricted) {
            if (request.getFilters() == null) request.setFilters(new ArrayList<>());
            request.getFilters().add(
                    new SearchFilter("borrower.id", currentUser.getId(), SearchFilter.Type.EQUALS)
            );
        }

        return super.search(request);
    }

    public Optional<Loan> findByIdForRead(Long id) {
        return repository.findById(id).map(loan -> {
            validateAccess(loan);
            return loan;
        });
    }

    @Override
    @Transactional
    @TransactsInventory(type = InventoryTransactionType.LOAN)
    public Loan save(Loan entity) {
        ItemListValidator.validateNoDuplicates(entity.getItems(), i -> i.getItem().getId());
        validateAccess(entity);
        if (entity.getId() == null) {
            userService.validateEnabled(entity.getBorrower());
            userService.validateNoOverdueLoans(entity.getBorrower());
        }
        boolean isNew = entity.getId() == null;
        if (entity.getLoanDate() == null) {
            entity.setLoanDate(Instant.now());
        }
        if (entity.getDeadline() != null && entity.getDeadline().isBefore(entity.getLoanDate())) {
            throw new WarnException("O prazo de devolução não pode ser anterior à data do empréstimo.");
        }
        if (entity.getId() != null && entity.getStatus() == null) {
            repository.findById(entity.getId()).ifPresent(dbLoan -> entity.setStatus(dbLoan.getStatus()));
        }
        if (entity.getStatus() == null) {
            entity.setStatus(LoanStatus.ONGOING);
        }

        Loan existing = entity.getId() != null ? repository.findById(entity.getId()).orElse(null) : null;
        List<LoanItem> oldItems = existing != null ? new ArrayList<>(existing.getItems()) : List.of();
        inventoryDiffService.validateChanges(oldItems, entity.getItems());

        for (LoanItem item : entity.getItems()) {
            item.setLoan(entity);
        }

        Loan saved = super.save(entity);

        inventoryDiffService.applyDiff(saved.getId(), oldItems, saved.getItems(), InventoryTransactionType.LOAN);

        if (!isNew) {
            issueRepository.findByLoan(saved)
                    .ifPresent(issue -> issue.setObservation(Issue.observationFor(saved)));
        }
        if (isNew) {
            eventPublisher.publishEvent(new LoanCreatedEvent(saved.getId()));
        }
        return refreshStatus(saved);
    }

    @Override
    public void deleteById(Long id) {
        var optEntity = findById(id);
        if (optEntity.isPresent()) {
            validateAccess(optEntity.get());
            super.deleteById(optEntity.get().getId());
        }
    }

    private void validateAccess(Loan entity) {
        if (entity.getId() == null) return;

        var dbEntity = repository.findById(entity.getId()).orElse(null);
        if (dbEntity == null) return;

        if (!Objects.equals(dbEntity.getBorrower().getId(), userService.getCurrentUser().getId()) && !userService.hasPrivilegedAcess()) {
            throw new AccessDeniedException("Você não tem acesso para este registro");
        }
    }

    public List<LoanItem> getActiveLoansForItem(Long itemId) {
        return repository.findActiveByItem(itemId);
    }

    public List<LoanItem> getHistoryForItem(Long itemId) {
        return repository.findHistoryByItem(itemId);
    }

    public List<PendingItemDTO> getPendingItemsForBorrower(Long borrowerId) {
        User currentUser = userService.getCurrentUser();
        if (!Objects.equals(currentUser.getId(), borrowerId) && !userService.hasPrivilegedAcess()) {
            throw new AccessDeniedException("Você não tem acesso para este registro");
        }
        return repository.findPendingItemsByBorrower(borrowerId);
    }

    public Loan refreshStatus(Loan loan) {
        if (loan == null || loan.getId() == null) {
            return loan;
        }

        Loan persistedLoan = repository.findById(loan.getId()).orElse(null);
        if (persistedLoan == null) {
            return loan;
        }

        LoanStatus previousStatus = persistedLoan.getStatus();
        LoanStatus newStatus = resolveStatus(persistedLoan);
        if (newStatus != previousStatus) {
            persistedLoan.setStatus(newStatus);
            Loan updated = repository.save(persistedLoan);
            if (newStatus == LoanStatus.COMPLETED) {
                eventPublisher.publishEvent(new LoanCompletedEvent(updated.getId()));
            } else if (newStatus == LoanStatus.OVERDUE) {
                eventPublisher.publishEvent(new LoanOverdueEvent(updated.getId()));
            }
            return updated;
        }
        return persistedLoan;
    }

    private LoanStatus resolveStatus(Loan loan) {
        BigDecimal expectedReturn = defaultZero(repository.sumReturnableQuantity(loan.getId()));

        // Nothing to return → auto-completed
        if (expectedReturn.compareTo(BigDecimal.ZERO) == 0) {
            return LoanStatus.COMPLETED;
        }

        BigDecimal returned = defaultZero(returnRepository.sumQuantityReturnedByLoan(loan.getId()));
        BigDecimal issued = defaultZero(returnRepository.sumQuantityIssuedByLoan(loan.getId()));
        BigDecimal settled = returned.add(issued);

        if (settled.compareTo(expectedReturn) >= 0) {
            return LoanStatus.COMPLETED;
        }

        Instant deadline = loan.getDeadline();
        if (deadline != null) {
            LocalDate deadlineDate = deadline.atZone(LOAN_ZONE).toLocalDate();
            LocalDate today = LocalDate.now(LOAN_ZONE);
            if (today.isAfter(deadlineDate)) {
                return LoanStatus.OVERDUE;
            }
        }
        return LoanStatus.ONGOING;
    }

    private BigDecimal defaultZero(BigDecimal value) {
        return value != null ? value : BigDecimal.ZERO;
    }
}
