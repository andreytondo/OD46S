package br.edu.utfpr.dainf.event;

/** A new loan was registered. */
public record LoanCreatedEvent(Long loanId) {
}
