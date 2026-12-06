package com.notedrop.app.model

import kotlin.math.max

enum class Rating { AGAIN, HARD, GOOD, EASY }

private const val DAY = 24 * 60 * 60 * 1000L

/**
 * Spaced repetition (SM-2 style): Again brings the card back in 10 minutes and resets it; Hard
 * grows the interval a little; Good multiplies it by the card's ease; Easy more, and raises the ease.
 */
fun Card.reviewed(r: Rating, now: Long = System.currentTimeMillis()): Card = when (r) {
    Rating.AGAIN -> copy(reps = 0, interval = 0f, ease = max(1.3f, ease - 0.2f), due = now + 10 * 60 * 1000L)
    Rating.HARD -> {
        val days = max(1f, interval * 1.2f)
        copy(reps = reps + 1, interval = days, ease = max(1.3f, ease - 0.15f), due = now + (days * DAY).toLong())
    }
    Rating.GOOD -> {
        val days = when (reps) { 0 -> 1f; 1 -> 3f; else -> max(1f, interval * ease) }
        copy(reps = reps + 1, interval = days, due = now + (days * DAY).toLong())
    }
    Rating.EASY -> {
        val days = when (reps) { 0 -> 4f; 1 -> 6f; else -> max(1f, interval * ease * 1.3f) }
        copy(reps = reps + 1, interval = days, ease = ease + 0.15f, due = now + (days * DAY).toLong())
    }
}

/** "10 min", "3 days"... for the rating buttons. */
fun Card.nextIn(r: Rating, now: Long = System.currentTimeMillis()): String {
    val ms = reviewed(r, now).due - now
    val min = ms / 60000
    return when {
        min < 60 -> "$min min"
        min < 60 * 24 -> "${min / 60} h"
        else -> { val d = Math.round(ms / DAY.toDouble()); if (d == 1L) "1 day" else if (d < 60) "$d days" else "${d / 30} months" }
    }
}
