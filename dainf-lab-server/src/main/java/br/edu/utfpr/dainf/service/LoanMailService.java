package br.edu.utfpr.dainf.service;

import br.edu.utfpr.dainf.event.LoanCompletedEvent;
import br.edu.utfpr.dainf.event.LoanCreatedEvent;
import br.edu.utfpr.dainf.event.LoanOverdueEvent;
import br.edu.utfpr.dainf.mail.Mail;
import br.edu.utfpr.dainf.mail.MailService;
import br.edu.utfpr.dainf.model.Loan;
import br.edu.utfpr.dainf.model.LoanItem;
import br.edu.utfpr.dainf.model.Return;
import br.edu.utfpr.dainf.repository.LoanRepository;
import br.edu.utfpr.dainf.repository.ReturnRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;

import java.math.BigDecimal;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Sends the loan e-mails on another thread, only after the transaction that published the event
 * has committed: before that, the loan (or its new status) is not visible to this thread.
 * {@code fallbackExecution} covers publishers with no transaction, such as the status scheduler.
 */
@Slf4j
@Service
public class LoanMailService {

    private static final ZoneId BRAZIL_ZONE = ZoneId.of("America/Sao_Paulo");
    private static final DateTimeFormatter DATE_FORMATTER =
            DateTimeFormatter.ofPattern("dd/MM/yyyy").withZone(BRAZIL_ZONE);

    private final MailService mailService;
    private final LoanRepository loanRepository;

    private final ReturnRepository returnRepository;

    public LoanMailService(MailService mailService, LoanRepository loanRepository, ReturnRepository returnRepository) {
        this.mailService = mailService;
        this.loanRepository = loanRepository;
        this.returnRepository = returnRepository;
    }

    /**
     * Lembrete de prazo próximo, num único e-mail com os itens pendentes de todos os empréstimos
     * informados (do mesmo mutuário). Síncrono, ao contrário dos demais: quem chama só marca
     * os empréstimos como avisados se o envio tiver dado certo.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public boolean sendLoanReminder(List<Long> loanIds) {
        List<Loan> loans = loanIds.stream().map(this::findLoan).filter(Objects::nonNull).toList();
        if (loans.isEmpty()) return false;
        Loan first = loans.get(0);
        String email = borrowerEmail(first);
        if (email == null) return false;

        List<Map<String, Object>> pending = new ArrayList<>();
        for (Loan loan : loans) {
            for (Map<String, Object> item : pendingItems(loan)) {
                Map<String, Object> line = new java.util.HashMap<>(item);
                line.put("deadline", DATE_FORMATTER.format(loan.getDeadline()));
                pending.add(line);
            }
        }
        if (pending.isEmpty()) return false;

        try {
            String content = mailService.buildTemplate("loan-reminder", Map.of(
                    "borrowerName", first.getBorrower().getNome(),
                    "items", pending
            ));
            mailService.send(Mail.builder()
                    .to(List.of(email))
                    .subject("Lembrete: o prazo do seu empréstimo está próximo")
                    .content(content)
                    .build());
            return true;
        } catch (Exception e) {
            log.error("Falha ao enviar lembrete de devolução para {}: {}", email, e.getMessage());
            return false;
        }
    }

    /** Itens do empréstimo com quantidade ainda não devolvida nem baixada. */
    private List<Map<String, Object>> pendingItems(Loan loan) {
        Return loanReturn = returnRepository.findByLoanId(loan.getId());
        Map<Long, BigDecimal> settled = loanReturn == null ? Map.of() : loanReturn.getItems().stream()
                .collect(Collectors.toMap(
                        i -> i.getItem().getId(),
                        i -> Objects.requireNonNullElse(i.getQuantityReturned(), BigDecimal.ZERO)
                                .add(Objects.requireNonNullElse(i.getQuantityIssued(), BigDecimal.ZERO)),
                        BigDecimal::add));

        List<Map<String, Object>> pending = new ArrayList<>();
        for (LoanItem loanItem : loan.getItems()) {
            BigDecimal quantity = loanItem.getQuantity()
                    .subtract(settled.getOrDefault(loanItem.getItem().getId(), BigDecimal.ZERO));
            if (quantity.signum() > 0) {
                pending.add(Map.of("name", loanItem.getItem().getName(), "quantity", quantity));
            }
        }
        return pending;
    }

    @Async
    @TransactionalEventListener(fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public void sendLoanCreated(LoanCreatedEvent event) {
        Loan loan = findLoan(event.loanId());
        if (loan == null) return;
        String email = borrowerEmail(loan);
        if (email == null) return;

        try {
            String content = mailService.buildTemplate("loan-created", Map.of(
                    "borrowerName", loan.getBorrower().getNome(),
                    "loanDate", DATE_FORMATTER.format(loan.getLoanDate()),
                    "deadline", loan.getDeadline() != null ? DATE_FORMATTER.format(loan.getDeadline()) : "Sem prazo definido",
                    "items", loan.getItems() != null ? loan.getItems() : List.of()
            ));
            mailService.send(Mail.builder()
                    .to(List.of(email))
                    .subject("Novo empréstimo registrado")
                    .content(content)
                    .build());
        } catch (Exception e) {
            log.error("Falha ao enviar e-mail de novo empréstimo para {}: {}", email, e.getMessage());
        }
    }

    @Async
    @TransactionalEventListener(fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public void sendLoanCompleted(LoanCompletedEvent event) {
        Loan loan = findLoan(event.loanId());
        if (loan == null) return;
        String email = borrowerEmail(loan);
        if (email == null) return;

        try {
            String content = mailService.buildTemplate("loan-completed", Map.of(
                    "borrowerName", loan.getBorrower().getNome(),
                    "loanDate", DATE_FORMATTER.format(loan.getLoanDate()),
                    "items", loan.getItems() != null ? loan.getItems() : List.of()
            ));
            mailService.send(Mail.builder()
                    .to(List.of(email))
                    .subject("Empréstimo concluído")
                    .content(content)
                    .build());
        } catch (Exception e) {
            log.error("Falha ao enviar e-mail de empréstimo concluído para {}: {}", email, e.getMessage());
        }
    }

    @Async
    @TransactionalEventListener(fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public void sendLoanOverdue(LoanOverdueEvent event) {
        Loan loan = findLoan(event.loanId());
        if (loan == null) return;
        String email = borrowerEmail(loan);
        if (email == null) return;

        try {
            String content = mailService.buildTemplate("loan-overdue", Map.of(
                    "borrowerName", loan.getBorrower().getNome(),
                    "deadline", loan.getDeadline() != null ? DATE_FORMATTER.format(loan.getDeadline()) : "Sem prazo definido",
                    "items", loan.getItems() != null ? loan.getItems() : List.of()
            ));
            mailService.send(Mail.builder()
                    .to(List.of(email))
                    .subject("Empréstimo em atraso")
                    .content(content)
                    .build());
        } catch (Exception e) {
            log.error("Falha ao enviar e-mail de empréstimo em atraso para {}: {}", email, e.getMessage());
        }
    }

    private Loan findLoan(Long loanId) {
        Loan loan = loanRepository.findById(loanId).orElse(null);
        if (loan == null) {
            log.warn("E-mail não enviado: empréstimo {} não encontrado", loanId);
        }
        return loan;
    }

    private String borrowerEmail(Loan loan) {
        if (loan.getBorrower() == null) return null;
        String email = loan.getBorrower().getEmail();
        return (email != null && !email.isBlank()) ? email : null;
    }
}
