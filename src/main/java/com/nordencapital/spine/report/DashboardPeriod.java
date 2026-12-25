package com.nordencapital.spine.report;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

/** A calendar month, quarter or year of the dashboard (no database). */
enum DashboardPeriod {

	MONTH(1), QUARTER(3), YEAR(12);

	private final int months;

	DashboardPeriod(int months) {
		this.months = months;
	}

	/** The period that contains {@code date}. */
	Range containing(LocalDate date) {
		int firstMonth = (date.getMonthValue() - 1) / this.months * this.months + 1;
		return from(LocalDate.of(date.getYear(), firstMonth, 1));
	}

	/** The whole period just before {@code range}. */
	Range before(Range range) {
		return from(range.from().minusMonths(this.months));
	}

	/**
	 * What {@code range} is compared with: the whole period before when it is finished, else
	 * the same number of days as elapsed (today included), at most the whole period before.
	 */
	Range previous(Range range, LocalDate today) {
		Range before = before(range);
		if (!range.contains(today)) {
			return before;
		}
		LocalDate sameDay = before.from().plusDays(ChronoUnit.DAYS.between(range.from(), today));
		return sameDay.isBefore(before.to()) ? new Range(before.from(), sameDay) : before;
	}

	private Range from(LocalDate first) {
		return new Range(first, first.plusMonths(this.months).minusDays(1));
	}

	/** Both dates included. */
	record Range(LocalDate from, LocalDate to) {

		boolean contains(LocalDate date) {
			return !date.isBefore(this.from) && !date.isAfter(this.to);
		}

	}

}
