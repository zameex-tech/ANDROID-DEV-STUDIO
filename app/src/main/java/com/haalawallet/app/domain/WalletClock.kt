package com.haalawallet.app.domain

import java.util.Locale
import java.util.UUID

/** Injected time and ID sources for deterministic tests. */
interface WalletClock {
    fun nowMillis(): Long

    fun todayEpochDay(): Long

    fun newId(): String

    fun actor(): String
}

class SystemWalletClock(
    private val actorId: String = "local-device"
) : WalletClock {
    override fun nowMillis(): Long = System.currentTimeMillis()

    override fun todayEpochDay(): Long = Math.floorDiv(nowMillis(), EpochDates.MILLIS_PER_DAY)

    /** UUIDv4 in canonical lowercase hyphenated form. */
    override fun newId(): String = UUID.randomUUID().toString()

    override fun actor(): String = actorId
}

class FixedWalletClock(
    private var now: Long,
    private val actorId: String = "test-device",
    private val idSequence: Iterator<String> = generateIds()
) : WalletClock {
    override fun nowMillis(): Long = now

    override fun todayEpochDay(): Long = Math.floorDiv(now, EpochDates.MILLIS_PER_DAY)

    override fun newId(): String = idSequence.next()

    override fun actor(): String = actorId

    fun advanceBy(millis: Long) {
        now = MoneyMath.add(now, millis)
    }

    companion object {
        fun generateIds(prefix: String = "id", limit: Int = 1_000_000): Iterator<String> {
            var counter = 0
            return object : Iterator<String> {
                override fun hasNext(): Boolean = counter < limit

                override fun next(): String {
                    if (!hasNext()) throw NoSuchElementException("Fixed ID sequence exhausted")
                    counter++
                    return String.format(Locale.ROOT, "%s-%06d", prefix, counter)
                }
            }
        }
    }
}
