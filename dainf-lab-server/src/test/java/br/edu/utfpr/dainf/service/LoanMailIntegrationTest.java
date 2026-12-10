package br.edu.utfpr.dainf.service;

import br.edu.utfpr.dainf.controller.CategoryController;
import br.edu.utfpr.dainf.controller.FornecedorController;
import br.edu.utfpr.dainf.controller.ItemController;
import br.edu.utfpr.dainf.controller.PurchaseController;
import br.edu.utfpr.dainf.dto.CategoryDTO;
import br.edu.utfpr.dainf.dto.FornecedorDTO;
import br.edu.utfpr.dainf.dto.ItemDTO;
import br.edu.utfpr.dainf.dto.PurchaseDTO;
import br.edu.utfpr.dainf.dto.PurchaseItemDTO;
import br.edu.utfpr.dainf.enums.ItemType;
import br.edu.utfpr.dainf.enums.UnidadeFederativa;
import br.edu.utfpr.dainf.enums.UserRole;
import br.edu.utfpr.dainf.mail.Mail;
import br.edu.utfpr.dainf.mail.MailService;
import br.edu.utfpr.dainf.mail.MailServiceImpl;
import br.edu.utfpr.dainf.model.Item;
import br.edu.utfpr.dainf.model.Loan;
import br.edu.utfpr.dainf.model.LoanItem;
import br.edu.utfpr.dainf.model.Return;
import br.edu.utfpr.dainf.model.ReturnItem;
import br.edu.utfpr.dainf.model.User;
import br.edu.utfpr.dainf.repository.ItemRepository;
import br.edu.utfpr.dainf.repository.LoanRepository;
import br.edu.utfpr.dainf.repository.UserRepository;
import br.edu.utfpr.dainf.shared.ApplicationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatcher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.thymeleaf.TemplateEngine;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * Loan e-mails are sent by another thread, which only sees committed data. These tests run
 * against a real transaction manager (no mocked LoanMailService) so that the ordering between
 * the commit and the e-mail is actually exercised.
 */
@ApplicationTest
class LoanMailIntegrationTest {

    private static final String CREATED = "Novo empréstimo registrado";
    private static final String COMPLETED = "Empréstimo concluído";
    private static final String OVERDUE = "Empréstimo em atraso";
    private static final String REMINDER = "Lembrete: o prazo do seu empréstimo está próximo";

    /** How long to wait for an expected e-mail. */
    private static final int SEND_TIMEOUT_MS = 5000;
    /** How long to watch before concluding an e-mail was not sent. */
    private static final int QUIET_PERIOD_MS = 500;

    @MockitoBean
    MailService mailService;

    @Autowired TemplateEngine templateEngine;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired LoanReminderScheduler reminderScheduler;
    @Autowired LoanService loanService;
    @Autowired ReturnService returnService;
    @Autowired LoanRepository loanRepository;
    @Autowired UserRepository userRepository;
    @Autowired ItemRepository itemRepository;
    @Autowired CategoryController categoryController;
    @Autowired ItemController itemController;
    @Autowired FornecedorController fornecedorController;
    @Autowired PurchaseController purchaseController;

    private TransactionTemplate transaction;
    private User borrower;
    private Item item;
    private String itemName;

    @BeforeEach
    void setUp() {
        transaction = new TransactionTemplate(transactionManager);

        // Render the real templates, so a broken template or a lazy-loading error fails the test.
        MailServiceImpl renderer = new MailServiceImpl(null, templateEngine);
        doAnswer(inv -> renderer.buildTemplate(inv.getArgument(0), inv.<Map<String, Object>>getArgument(1)))
                .when(mailService).buildTemplate(anyString(), anyMap());

        String unique = UUID.randomUUID().toString().substring(0, 8);
        borrower = userRepository.save(User.builder()
                .email("mail-" + unique + "@loan-mail-test.com")
                .password("Admin1")
                .nome("Mutuário " + unique)
                .telefone("46999999999")
                .role(UserRole.valueOf(UserRole.ADMIN))
                .enabled(true)
                .build());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(borrower, null, borrower.getAuthorities()));

        itemName = "Item " + unique;
        item = createStockedItem(unique);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void newLoan_sendsCreatedEmailOnlyAfterCommit() {
        transaction.executeWithoutResult(status -> {
            loanService.save(newLoan(deadlineInDays(7)));
            // Transaction still open: nothing may be sent yet.
            verify(mailService, after(QUIET_PERIOD_MS).never()).send(any());
        });

        verify(mailService, timeout(SEND_TIMEOUT_MS)).send(argThat(mail(CREATED)));
    }

    @Test
    void newLoan_createdEmailWarnsAboutDefectReportingWindow() {
        loanService.save(newLoan(deadlineInDays(7)));

        verify(mailService, timeout(SEND_TIMEOUT_MS)).send(argThat(sent -> mail(CREATED).matches(sent)
                && sent.getContent().contains("o mutuário tem até 2 horas")
                && sent.getContent().contains("Não será aceita a devolução de itens apresentando defeito")));
    }

    @Test
    void newLoan_rolledBack_sendsNothing() {
        transaction.executeWithoutResult(status -> {
            loanService.save(newLoan(deadlineInDays(7)));
            status.setRollbackOnly();
        });

        verify(mailService, after(QUIET_PERIOD_MS).never()).send(any());
    }

    @Test
    void fullReturn_sendsCompletedEmailOnlyAfterCommit() {
        Loan loan = loanService.save(newLoan(deadlineInDays(7)));
        verify(mailService, timeout(SEND_TIMEOUT_MS)).send(argThat(mail(CREATED)));

        transaction.executeWithoutResult(status -> {
            returnService.save(fullReturnOf(loan));
            verify(mailService, after(QUIET_PERIOD_MS).never()).send(argThat(mail(COMPLETED)));
        });

        verify(mailService, timeout(SEND_TIMEOUT_MS)).send(argThat(mail(COMPLETED)));
    }

    @Test
    void fullReturn_rolledBack_doesNotSendCompletedEmail() {
        Loan loan = loanService.save(newLoan(deadlineInDays(7)));

        transaction.executeWithoutResult(status -> {
            returnService.save(fullReturnOf(loan));
            status.setRollbackOnly();
        });

        verify(mailService, after(QUIET_PERIOD_MS).never()).send(argThat(mail(COMPLETED)));
    }

    /** The scheduler calls refreshStatus with no surrounding transaction. */
    @Test
    void refreshStatus_outsideTransaction_sendsOverdueEmail() {
        Loan loan = loanService.save(newLoan(deadlineInDays(7)));
        // Push the deadline into the past directly; LoanService.save would reject it.
        transaction.executeWithoutResult(status -> loanRepository.findById(loan.getId()).orElseThrow()
                .setDeadline(Instant.now().minus(3, ChronoUnit.DAYS)));

        loanService.refreshStatus(loan);

        verify(mailService, timeout(SEND_TIMEOUT_MS)).send(argThat(mail(OVERDUE)));
    }

    @Test
    void reminder_deadlineWithinAWeek_isSentOnlyOnce() {
        Loan loan = loanService.save(longRunningLoan(deadlineInDays(7)));

        reminderScheduler.sendDueReminders();
        reminderScheduler.sendDueReminders();

        verify(mailService, times(1)).send(argThat(mail(REMINDER)));
    }

    @Test
    void reminder_deadlineToday_isStillSent() {
        loanService.save(longRunningLoan(Instant.now().plus(1, ChronoUnit.HOURS)));

        reminderScheduler.sendDueReminders();

        verify(mailService, times(1)).send(argThat(mail(REMINDER)));
    }

    @Test
    void reminder_borrowerWithSeveralLoans_getsASingleEmail() {
        loanService.save(longRunningLoan(deadlineInDays(3)));
        loanService.save(longRunningLoan(deadlineInDays(5)));

        reminderScheduler.sendDueReminders();
        reminderScheduler.sendDueReminders();

        verify(mailService, times(1)).send(argThat(mail(REMINDER)));
    }

    @Test
    void reminder_deadlineExtended_isSentAgainForTheNewDeadline() {
        Loan loan = loanService.save(longRunningLoan(deadlineInDays(3)));
        reminderScheduler.sendDueReminders();

        transaction.executeWithoutResult(status -> loanRepository.findById(loan.getId()).orElseThrow()
                .setDeadline(deadlineInDays(6)));
        reminderScheduler.sendDueReminders();

        verify(mailService, times(2)).send(argThat(mail(REMINDER)));
    }

    @Test
    void reminder_sendFailure_isRetriedOnTheNextRun() {
        loanService.save(longRunningLoan(deadlineInDays(5)));
        verify(mailService, timeout(SEND_TIMEOUT_MS)).send(argThat(mail(CREATED)));
        doThrow(new RuntimeException("SMTP fora do ar")).doNothing()
                .when(mailService).send(argThat(mail(REMINDER)));

        reminderScheduler.sendDueReminders();
        reminderScheduler.sendDueReminders();
        reminderScheduler.sendDueReminders();

        verify(mailService, times(2)).send(argThat(mail(REMINDER)));
    }

    @Test
    void reminder_notSentWhenFarFromDeadline_shortLoan_orAlreadyReturned() {
        loanService.save(longRunningLoan(deadlineInDays(9)));
        loanService.save(newLoan(deadlineInDays(7)));
        returnService.save(fullReturnOf(loanService.save(longRunningLoan(deadlineInDays(5)))));

        reminderScheduler.sendDueReminders();

        verify(mailService, never()).send(argThat(mail(REMINDER)));
    }

    /** Matches an e-mail of the given kind for this test's borrower, with the item rendered in it. */
    private ArgumentMatcher<Mail> mail(String subject) {
        return sent -> sent != null
                && subject.equals(sent.getSubject())
                && sent.getTo().contains(borrower.getEmail())
                && sent.getContent().contains(itemName);
    }

    private Instant deadlineInDays(int days) {
        return Instant.now().plus(days, ChronoUnit.DAYS);
    }

    private Loan newLoan(Instant deadline) {
        Loan loan = new Loan();
        loan.setBorrower(borrower);
        loan.setLoanDate(Instant.now());
        loan.setDeadline(deadline);
        loan.setItems(new ArrayList<>(List.of(new LoanItem(null, null, item, true, BigDecimal.ONE))));
        return loan;
    }

    private Loan longRunningLoan(Instant deadline) {
        Loan loan = newLoan(deadline);
        loan.setLoanDate(Instant.now().minus(30, ChronoUnit.DAYS));
        return loan;
    }

    private Return fullReturnOf(Loan loan) {
        Loan reference = new Loan();
        reference.setId(loan.getId());
        ReturnItem returnItem = new ReturnItem(null, null, item, BigDecimal.ONE, BigDecimal.ZERO);
        return new Return(null, reference, Instant.now(), null, new ArrayList<>(List.of(returnItem)));
    }

    private Item createStockedItem(String unique) {
        String categoryName = "Categoria " + unique;
        Long categoryId = categoryController.create(new CategoryDTO(null, categoryName, "icon", List.of())).getBody();
        Long itemId = itemController.create(ItemDTO.builder()
                .name(itemName)
                .category(new CategoryDTO(categoryId, categoryName, "icon", List.of()))
                .type(ItemType.CONSUMABLE)
                .build()).getBody();

        FornecedorDTO fornecedor = new FornecedorDTO(null, "Fornecedor " + unique, "Razão " + unique,
                "35258347000113", null, "Rua Teste", null, "mail@gmail.com", "46999990000", "Pato Branco",
                UnidadeFederativa.PR);
        fornecedor.setId(fornecedorController.create(fornecedor).getBody());

        purchaseController.create(PurchaseDTO.builder()
                .date(Instant.now())
                .fornecedor(fornecedor)
                .items(List.of(PurchaseItemDTO.builder()
                        .item(ItemDTO.builder().id(itemId).build())
                        .quantity(new BigDecimal("10"))
                        .price(BigDecimal.ONE)
                        .build()))
                .build());

        return itemRepository.findById(itemId).orElseThrow();
    }
}
