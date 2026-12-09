package com.nordencapital.spine.balance;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Predicate;

/**
 * All the cuts of a balance together (no database). Each cut is its own series
 * ({@link BalanceMath}) with its own amount. The money taken between two dates is, for each
 * cut, (its cut dates in that time) × its amount, added up. The start amount is the balance
 * at the END of the start date, so only the cut dates after it count.
 */
record BalanceSchedule(List<Cut> cuts) {

	/** Past this many days we stop looking for the empty or low date (thousands of years). */
	static final long MAX_DAYS = 2_000_000L;

	/** One cut series and the money it takes each time. */
	record Cut(BalanceMath math, BigDecimal amount) {
	}

	/** Money taken by all the cuts in (after, upTo]. */
	BigDecimal taken(LocalDate after, LocalDate upTo) {
		BigDecimal total = BigDecimal.ZERO;
		for (Cut cut : this.cuts) {
			long count = cut.math().cutsBetween(after, upTo);
			if (count > 0) {
				total = total.add(cut.amount().multiply(BigDecimal.valueOf(count)));
			}
		}
		return total;
	}

	/** Guessed balance on {@code date}: start − money taken since the start date, never below 0. */
	BigDecimal guess(BigDecimal start, LocalDate startDate, LocalDate date) {
		BigDecimal left = start.subtract(taken(startDate, date));
		return (left.signum() < 0) ? BigDecimal.ZERO.setScale(2) : left.setScale(2);
	}

	/**
	 * The cut date that takes the guess to $0: the start date itself when the start is 0,
	 * else the first date where the money taken reaches the start (null if too far away).
	 */
	LocalDate emptyDate(BigDecimal start, LocalDate startDate) {
		if (start.signum() <= 0) {
			return startDate;
		}
		return firstDate(startDate, (taken) -> taken.compareTo(start) >= 0);
	}

	/**
	 * The first date the guess is under the limit: the start date when it already is, else
	 * the first date where the money taken is more than start − limit.
	 */
	LocalDate belowLimitDate(BigDecimal start, LocalDate startDate, BigDecimal limit) {
		if (start.compareTo(limit) < 0) {
			return startDate;
		}
		BigDecimal room = start.subtract(limit);
		return firstDate(startDate, (taken) -> taken.compareTo(room) > 0);
	}

	/**
	 * The first date after {@code startDate} where the money taken since then matches (the
	 * money taken only grows, so this is a binary search over days). Null if too far away.
	 */
	private LocalDate firstDate(LocalDate startDate, Predicate<BigDecimal> reached) {
		long low = 0;
		long high = MAX_DAYS;
		if (!reached.test(taken(startDate, startDate.plusDays(high)))) {
			return null;
		}
		// not reached at low, reached at high
		while (high - low > 1) {
			long mid = (low + high) >>> 1;
			if (reached.test(taken(startDate, startDate.plusDays(mid)))) {
				high = mid;
			}
			else {
				low = mid;
			}
		}
		return startDate.plusDays(high);
	}

	/** The soonest cut date after {@code date}, over all the cuts. */
	LocalDate nextCutAfter(LocalDate date) {
		LocalDate next = null;
		for (Cut cut : this.cuts) {
			LocalDate d = cut.math().nextCutAfter(date);
			if (next == null || d.isBefore(next)) {
				next = d;
			}
		}
		return next;
	}

	/** The money taken on the soonest cut date after {@code date} (all the cuts of that day). */
	BigDecimal nextCutAmount(LocalDate date) {
		LocalDate next = nextCutAfter(date);
		return (next != null) ? taken(date, next).setScale(2) : BigDecimal.ZERO.setScale(2);
	}

	/** Cost a month: every cut's cost a month, added up. */
	BigDecimal perMonth() {
		BigDecimal total = BigDecimal.ZERO.setScale(2);
		for (Cut cut : this.cuts) {
			total = total.add(cut.math().perMonth(cut.amount()));
		}
		return total;
	}

	/** The biggest cut amount. */
	BigDecimal biggest() {
		return this.cuts.stream().map(Cut::amount).max(BigDecimal::compareTo).orElse(BigDecimal.ZERO).setScale(2);
	}

}
