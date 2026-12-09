package br.edu.utfpr.dainf.repository;

import br.edu.utfpr.dainf.dto.LoanCountByDay;
import br.edu.utfpr.dainf.dto.LoanStatusSummary;
import br.edu.utfpr.dainf.dto.PendingItemDTO;
import br.edu.utfpr.dainf.enums.LoanStatus;
import br.edu.utfpr.dainf.model.Loan;
import br.edu.utfpr.dainf.model.LoanItem;
import br.edu.utfpr.dainf.model.User;
import br.edu.utfpr.dainf.shared.CrudRepository;
import br.edu.utfpr.dainf.spec.LoanSpecExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

public interface LoanRepository extends CrudRepository<Long, Loan>, LoanSpecExecutor {
    List<Loan> findByBorrowerAndStatusIn(User borrower, List<LoanStatus> statuses);

    boolean existsByBorrowerIdAndStatus(Long borrowerId, LoanStatus status);

    @Query("SELECT li FROM LoanItem li " +
            "JOIN FETCH li.loan l " +
            "JOIN FETCH l.borrower " +
            "WHERE li.item.id = :itemId " +
            "AND l.status IN (br.edu.utfpr.dainf.enums.LoanStatus.ONGOING, br.edu.utfpr.dainf.enums.LoanStatus.OVERDUE)")
    List<LoanItem> findActiveByItem(
            @Param("itemId") Long itemId
    );

    @Query("SELECT li FROM LoanItem li " +
            "JOIN FETCH li.loan l " +
            "JOIN FETCH l.borrower " +
            "WHERE li.item.id = :itemId " +
            "ORDER BY l.loanDate DESC")
    List<LoanItem> findHistoryByItem(@Param("itemId") Long itemId);

    @Query(value = """
        SELECT
          COUNT(*) FILTER (WHERE status = 'ONGOING') AS ongoing_count,
          COUNT(*) FILTER (WHERE status = 'OVERDUE') AS overdue_count,
          COUNT(*) FILTER (WHERE status = 'COMPLETED') AS completed_count,
          COUNT(*) AS total_count
        FROM loan
        """, nativeQuery = true)
    LoanStatusSummary countByStatus();

    @Query(value = """
        SELECT
          COUNT(*) FILTER (WHERE status = 'ONGOING') AS ongoing_count,
          COUNT(*) FILTER (WHERE status = 'OVERDUE') AS overdue_count,
          COUNT(*) FILTER (WHERE status = 'COMPLETED') AS completed_count,
          COUNT(*) AS total_count
        FROM loan
        WHERE user_id = :borrowerId
        """, nativeQuery = true)
    LoanStatusSummary countByStatusForBorrower(@Param("borrowerId") Long borrowerId);

    @Query(value = """
        SELECT CAST(loan_date AS DATE) AS day, COUNT(*) AS total
        FROM loan
        WHERE loan_date BETWEEN :startDate AND :endDate
        GROUP BY CAST(loan_date AS DATE)
        ORDER BY CAST(loan_date AS DATE)
        """, nativeQuery = true)
    List<LoanCountByDay> countLoansByDay(
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate
    );

    @Query(value = """
        SELECT CAST(loan_date AS DATE) AS day, COUNT(*) AS total
        FROM loan
        WHERE loan_date BETWEEN :startDate AND :endDate
          AND user_id = :borrowerId
        GROUP BY CAST(loan_date AS DATE)
        ORDER BY CAST(loan_date AS DATE)
        """, nativeQuery = true)
    List<LoanCountByDay> countLoansByDayForBorrower(
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate,
            @Param("borrowerId") Long borrowerId
    );

    @Query("SELECT COALESCE(SUM(li.quantity), 0) FROM LoanItem li WHERE li.loan.id = :loanId")
    BigDecimal sumReturnableQuantity(@Param("loanId") Long loanId);

    @Query("SELECT l FROM Loan l WHERE l.status <> br.edu.utfpr.dainf.enums.LoanStatus.COMPLETED AND l.deadline IS NOT NULL AND l.deadline < :now")
    List<Loan> findNonCompletedPastDeadline(@Param("now") Instant now);

    @Query("SELECT l FROM Loan l WHERE l.status = br.edu.utfpr.dainf.enums.LoanStatus.ONGOING AND l.deadline >= :from AND l.deadline < :to")
    List<Loan> findOngoingWithDeadlineBetween(@Param("from") Instant from, @Param("to") Instant to);

    @Modifying
    @Transactional
    @Query("UPDATE Loan l SET l.reminderSentFor = :deadline WHERE l.id = :loanId")
    void markReminderSent(@Param("loanId") Long loanId, @Param("deadline") LocalDate deadline);

    @Query(value = """
        SELECT
          li.item_id AS item_id,
          i.name AS item_name,
          SUM(li.quantity) - SUM(COALESCE(ri.quantity_returned, 0) + COALESCE(ri.quantity_issued, 0)) AS pending_quantity
        FROM loan_item li
        JOIN loan l ON l.id = li.loan_id
        JOIN item i ON i.id = li.item_id
        LEFT JOIN return r ON r.loan_id = l.id
        LEFT JOIN return_item ri ON ri.return_id = r.id AND ri.item_id = li.item_id
        WHERE l.user_id = :borrowerId
          AND l.status IN ('ONGOING', 'OVERDUE')
        GROUP BY li.item_id, i.name
        HAVING SUM(li.quantity) - SUM(COALESCE(ri.quantity_returned, 0) + COALESCE(ri.quantity_issued, 0)) > 0
        ORDER BY i.name
        """, nativeQuery = true)
    List<PendingItemDTO> findPendingItemsByBorrower(@Param("borrowerId") Long borrowerId);
}
