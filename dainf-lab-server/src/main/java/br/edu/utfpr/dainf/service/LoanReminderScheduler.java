package br.edu.utfpr.dainf.service;

import br.edu.utfpr.dainf.model.Loan;
import br.edu.utfpr.dainf.repository.LoanRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;

/**
 * Avisa o mutuário uma semana antes do prazo. Olha a semana inteira, e não só o sétimo dia,
 * para recuperar envios perdidos (aplicação fora do ar, falha no servidor de e-mail).
 */
@Component
public class LoanReminderScheduler {

    private static final String ZONE_NAME = "America/Sao_Paulo";
    private static final ZoneId ZONE = ZoneId.of(ZONE_NAME);
    private static final int DAYS_BEFORE_DEADLINE = 7;

    private final LoanRepository loanRepository;
    private final LoanMailService loanMailService;

    public LoanReminderScheduler(LoanRepository loanRepository, LoanMailService loanMailService) {
        this.loanRepository = loanRepository;
        this.loanMailService = loanMailService;
    }

    @Scheduled(cron = "0 0 8 * * *", zone = ZONE_NAME)
    public void sendDueReminders() {
        LocalDate today = LocalDate.now(ZONE);
        loanRepository.findOngoingWithDeadlineBetween(
                        today.plusDays(1).atStartOfDay(ZONE).toInstant(),
                        today.plusDays(DAYS_BEFORE_DEADLINE + 1).atStartOfDay(ZONE).toInstant())
                .forEach(this::remind);
    }

    private void remind(Loan loan) {
        LocalDate deadline = loan.getDeadline().atZone(ZONE).toLocalDate();
        // Já avisado para este prazo (prorrogar o prazo gera um novo aviso).
        if (deadline.equals(loan.getReminderSentFor())) return;
        // Empréstimo de até uma semana: o e-mail de registro já informou o prazo.
        LocalDate loanDate = loan.getLoanDate().atZone(ZONE).toLocalDate();
        if (!deadline.minusDays(DAYS_BEFORE_DEADLINE).isAfter(loanDate)) return;

        if (loanMailService.sendLoanReminder(loan.getId())) {
            loanRepository.markReminderSent(loan.getId(), deadline);
        }
    }
}
