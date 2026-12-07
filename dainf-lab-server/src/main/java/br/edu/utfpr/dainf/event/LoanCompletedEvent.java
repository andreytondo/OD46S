package br.edu.utfpr.dainf.event;

/** A loan moved to COMPLETED. */
public record LoanCompletedEvent(Long loanId) {
}
