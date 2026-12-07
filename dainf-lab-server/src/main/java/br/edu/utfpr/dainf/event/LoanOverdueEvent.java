package br.edu.utfpr.dainf.event;

/** A loan moved to OVERDUE. */
public record LoanOverdueEvent(Long loanId) {
}
