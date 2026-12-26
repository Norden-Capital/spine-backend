package com.nordencapital.spine.report;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;

import com.nordencapital.spine.common.ComingItem;
import com.nordencapital.spine.common.Totals;
import com.nordencapital.spine.transaction.TransactionResponse.UserRef;

/**
 * The company dashboard. Money is text like "123.45" (USD).
 * @param period MONTH, QUARTER, YEAR, or CUSTOM for a free range (from and to)
 * @param from first day of the period
 * @param to last day of the period
 * @param today the company day (Morocco)
 * @param current today is inside the period (never for CUSTOM: its days are all over or today)
 * @param count number of EXPENSE transactions in the period
 * @param incomeCount number of INCOME transactions in the period
 * @param months 12 months, oldest first
 * @param categories expenses per category, biggest first
 * @param incomeCategories income per category, biggest first
 * @param biggest the 5 largest expenses of the period, biggest first (ties: newest first)
 * @param daily money per day (MONTH and QUARTER; empty lists for YEAR)
 * @param members expenses per person, biggest first; the same for everyone
 * @param coming the next 14 days (does not depend on the period)
 */
public record DashboardResponse(String period, LocalDate from, LocalDate to, LocalDate today, boolean current,
		long count, long incomeCount, Totals totals, Previous previous, List<Month> months,
		List<CategorySpend> categories, List<CategoryIncome> incomeCategories, List<BigExpense> biggest, Daily daily,
		List<MemberSpend> members, Coming coming) {

	/** The time before, to compare with: the same number of days when the period is the current one. */
	@Schema(name = "DashboardPrevious")
	public record Previous(LocalDate from, LocalDate to, String out, String in) {
	}

	/** @param month like 2026-01 */
	@Schema(name = "DashboardMonth")
	public record Month(String month, String out, String in) {
	}

	/**
	 * @param parentName the main category's name when this is a subcategory, else null
	 * @param previousOut the same category in the previous range
	 */
	@Schema(name = "DashboardCategory")
	public record CategorySpend(UUID id, String name, String icon, @Schema(nullable = true) String parentName,
			String out, String previousOut) {
	}

	/** Like {@link CategorySpend}, for income. */
	@Schema(name = "DashboardIncomeCategory")
	public record CategoryIncome(UUID id, String name, String icon, @Schema(nullable = true) String parentName,
			String in, String previousIn) {
	}

	/**
	 * @param title the description, or the category's name when it is empty (like the list)
	 * @param parentName the main category's name when the category is a subcategory, else null
	 * @param icon the category's icon, for when no logo loads
	 */
	@Schema(name = "DashboardBigExpense")
	public record BigExpense(UUID id, String title, LocalDate date, String amount, String categoryName,
			@Schema(nullable = true) String parentName, List<String> logoUrls, String icon) {
	}

	/**
	 * Every day, oldest first, the empty ones too.
	 * @param current from the first day of the period to its last day, or today if sooner
	 * @param previous the WHOLE period before (not cut to the same number of days)
	 */
	@Schema(name = "DashboardDaily")
	public record Daily(List<Day> current, List<Day> previous) {
	}

	@Schema(name = "DashboardDay")
	public record Day(LocalDate date, String out, String in) {
	}

	@Schema(name = "DashboardMember")
	public record MemberSpend(UserRef user, String out) {
	}

	/**
	 * @param newMoney the sum of the REPEAT items
	 * @param fromBalances the sum of the BALANCE_CUT items
	 * @param items soonest first (repeats that are overdue come first, with their own date)
	 */
	@Schema(name = "DashboardComing")
	public record Coming(LocalDate from, LocalDate to, String newMoney, String fromBalances, List<ComingItem> items) {
	}

}
