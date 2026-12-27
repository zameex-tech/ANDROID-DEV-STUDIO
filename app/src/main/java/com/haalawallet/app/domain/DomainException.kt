package com.haalawallet.app.domain

internal fun <T : DomainException> T.causedBy(cause: Throwable): T = apply { initCause(cause) }

/**
 * Typed, non-destructive domain errors. Every failed command leaves the database unchanged.
 */
sealed class DomainException(message: String) : Exception(message) {
    sealed class Validation(message: String) : DomainException(message) {
        class InvalidAmount(message: String) : Validation(message)

        class InvalidDate(message: String) : Validation(message)

        class FutureDateNotAllowed(message: String) : Validation(message)

        class InvalidInput(message: String) : Validation(message)

        class ConfirmationRequired(message: String) : Validation(message)
    }

    class CurrencyNotSupported(code: String) : DomainException("Currency not supported: $code")

    class TransactionLimitExceeded(amountMinor: Long) :
        DomainException("Transaction amount $amountMinor exceeds maximum $MAX_TRANSACTION_MINOR minor units")

    class BalanceLimitExceeded(balanceMinor: Long) :
        DomainException("Balance $balanceMinor exceeds maximum $MAX_ACCOUNT_BALANCE_MINOR minor units")

    class AmountOverflow(operation: String) : DomainException("Checked arithmetic overflow in $operation")

    class CurrencyScaleMismatch(message: String) : DomainException(message)

    sealed class NotFound(entity: String, id: String) : DomainException("$entity not found: $id") {
        class Person(id: String) : NotFound("Person", id)

        class Account(id: String) : NotFound("Account", id)

        class Transaction(id: String) : NotFound("Transaction", id)
    }

    class AlreadyDeleted(id: String) : DomainException("Already deleted: $id")

    class ArchivedPerson(id: String) : DomainException("Person is archived: $id")

    class ClosedAccount(id: String) : DomainException("Account is closed: $id")

    class AccountHasOutstandingBalance(accountId: String) :
        DomainException("Account has outstanding balance: $accountId")

    class Overpayment(
        val accountId: String,
        val effectiveDate: Long,
        val requestedMinor: Long,
        val availableMinor: Long
    ) : DomainException(
        "Overpayment on account $accountId at epoch day $effectiveDate: " +
            "requested $requestedMinor minor units, available $availableMinor"
    )

    sealed class AllocationError(message: String) : DomainException(message) {
        class SumMismatch(message: String) : AllocationError(message)

        class TypeMismatch(message: String) : AllocationError(message)

        class AccountMismatch(message: String) : AllocationError(message)

        class DateInvalid(message: String) : AllocationError(message)

        class ExceedsObligation(message: String) : AllocationError(message)

        class MissingAllocation(message: String) : AllocationError(message)
    }

    class ObligationHasAllocations(id: String) :
        DomainException("Obligation $id has allocations and cannot be deleted without a reallocation plan")

    class VersionConflict(entity: String) : DomainException("Version conflict on $entity")

    class IdempotencyConflict(key: String) : DomainException("Idempotency key reused with different payload: $key")

    sealed class BackupError(message: String) : DomainException(message) {
        class Format(message: String) : BackupError(message)

        class Checksum(message: String) : BackupError(message)

        class SchemaVersion(message: String) : BackupError(message)

        class ReferentialIntegrity(message: String) : BackupError(message)

        class InvariantViolation(message: String) : BackupError(message)

        class Authentication(message: String) : BackupError(message)

        class UnsupportedRestoreMode(message: String) : BackupError(message)
    }
}
