package com.nordencapital.spine.report;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nordencapital.spine.auth.AuthUser;
import com.nordencapital.spine.balance.BalanceService;
import com.nordencapital.spine.common.ApiException;
import com.nordencapital.spine.common.ComingItem;
import com.nordencapital.spine.common.Totals;
import com.nordencapital.spine.logo.LogoService;
import com.nordencapital.spine.recurring.CompanyRecurring;
import com.nordencapital.spine.report.DashboardPeriod.Range;
import com.nordencapital.spine.report.DashboardResponse.BigExpense;
import com.nordencapital.spine.report.DashboardResponse.CategoryIncome;
import com.nordencapital.spine.report.DashboardResponse.CategorySpend;
import com.nordencapital.spine.report.DashboardResponse.Coming;
import com.nordencapital.spine.report.DashboardResponse.Daily;
import com.nordencapital.spine.report.DashboardResponse.Day;
import com.nordencapital.spine.report.DashboardResponse.MemberSpend;
import com.nordencapital.spine.report.DashboardResponse.Month;
import com.nordencapital.spine.report.DashboardResponse.Previous;
import com.nordencapital.spine.transaction.TransactionResponse.UserRef;
import com.nordencapital.spine.user.Actors;
import com.nordencapital.spine.user.User;
import com.nordencapital.spine.user.UserRepository;

/**
 * The numbers of the company dashboard, added up in SQL. Company tables only: the private
 * wallet is never read here. Things in the trash never count. "Today" is the company day
 * (Morocco time).
 */
@Service
public class DashboardService {

	/** Months in the chart. */
	private static final int MONTHS = 12;

	/** The "coming" list goes from today to this many days later (included). */
	private static final int COMING_DAYS = 14;

	/** The name of a free range (from and to) in the answer. */
	private static final String CUSTOM = "CUSTOM";

	/** A free range longer than this has no numbers per day (like a year). */
	private static final int DAILY_MAX_DAYS = 92;

	/** How many of the largest expenses are shown. */
	private static final int BIGGEST = 5;

	/** Earliest year accepted (keeps dates inside what Postgres and the client can show). */
	private static final int MIN_YEAR = 1900;

	/** Transactions not in the trash, between two dates (both included). */
	private static final String LIVE_BETWEEN = "t.deleted_at IS NULL AND t.date BETWEEN ? AND ?";

	private final JdbcTemplate jdbc;

	private final Actors actors;

	private final UserRepository users;

	private final CompanyRecurring recurring;

	private final BalanceService balances;

	private final LogoService logos;

	private final Clock clock;

	public DashboardService(JdbcTemplate jdbc, Actors actors, UserRepository users, CompanyRecurring recurring,
			BalanceService balances, LogoService logos, Clock clock) {
		this.jdbc = jdbc;
		this.actors = actors;
		this.users = users;
		this.recurring = recurring;
		this.balances = balances;
		this.logos = logos;
		this.clock = clock;
	}

	/**
	 * @param periodText MONTH (default), QUARTER or YEAR
	 * @param dateText any day of the period (default today)
	 * @param fromText first day of a free range; with {@code toText}, instead of a period
	 * @param toText last day of the free range (included), not after today
	 * @throws ApiException 400 {@code validation_error} (bad value, or a period that has not started)
	 */
	@Transactional(readOnly = true)
	public DashboardResponse dashboard(AuthUser principal, String periodText, String dateText, String fromText,
			String toText) {
		this.actors.active(principal);
		LocalDate today = LocalDate.now(this.clock.withZone(BalanceService.ZONE));
		if (hasText(fromText) || hasText(toText)) {
			Range range = freeRange(fromText, toText, today);
			long days = ChronoUnit.DAYS.between(range.from(), range.to()) + 1;
			Range before = new Range(range.from().minusDays(days), range.from().minusDays(1));
			return numbers(CUSTOM, range, before, before, days <= DAILY_MAX_DAYS, false, today);
		}
		DashboardPeriod period = period(periodText);
		Range range = period.containing(date(dateText, today));
		if (range.from().isAfter(today)) {
			throw invalid("date: this period has not started yet");
		}
		return numbers(period.name(), range, period.previous(range, today), period.before(range),
				period != DashboardPeriod.YEAR, range.contains(today), today);
	}

	/**
	 * @param previous what the range is compared with
	 * @param before the whole time before, for the numbers per day
	 * @param perDay with numbers per day
	 */
	private DashboardResponse numbers(String name, Range range, Range previous, Range before, boolean perDay,
			boolean current, LocalDate today) {

		Sums now = sums(range);
		Totals then = sums(previous).totals();
		List<CategorySpend> expenses = categories("EXPENSE", range, previous).stream()
			.map((c) -> new CategorySpend(c.id(), c.name(), c.icon(), c.parentName(), c.total(), c.previousTotal()))
			.toList();
		List<CategoryIncome> income = categories("INCOME", range, previous).stream()
			.map((c) -> new CategoryIncome(c.id(), c.name(), c.icon(), c.parentName(), c.total(), c.previousTotal()))
			.toList();
		Daily daily = perDay ? new Daily(days(range.from(), range.to().isAfter(today) ? today : range.to()),
				days(before.from(), before.to())) : new Daily(List.of(), List.of());

		return new DashboardResponse(name, range.from(), range.to(), today, current,
				now.counts().getOrDefault("EXPENSE", 0L), now.counts().getOrDefault("INCOME", 0L), now.totals(),
				new Previous(previous.from(), previous.to(), then.totalOut(), then.totalIn()), months(range, today),
				expenses, income, biggest(range), daily, members(range),
				coming(today));
	}

	/** How many and how much, per type. */
	private Sums sums(Range range) {
		Map<String, BigDecimal> sums = new HashMap<>();
		Map<String, Long> counts = new HashMap<>();
		this.jdbc.query("SELECT t.type, count(*) AS n, sum(t.amount) AS total FROM transactions t WHERE " + LIVE_BETWEEN
				+ " GROUP BY t.type", (rs) -> {
					sums.put(rs.getString("type"), rs.getBigDecimal("total"));
					counts.put(rs.getString("type"), rs.getLong("n"));
				}, range.from(), range.to());
		return new Sums(counts, Totals.fromSums(sums));
	}

	private record Sums(Map<String, Long> counts, Totals totals) {
	}

	/** Money per day, both dates included, the empty days too. */
	private List<Day> days(LocalDate from, LocalDate to) {
		Map<LocalDate, Map<String, BigDecimal>> sums = new HashMap<>();
		this.jdbc.query("SELECT t.date, t.type, sum(t.amount) AS total FROM transactions t WHERE " + LIVE_BETWEEN
				+ " GROUP BY t.date, t.type", (rs) -> {
					sums.computeIfAbsent(rs.getObject("date", LocalDate.class), (k) -> new HashMap<>())
						.put(rs.getString("type"), rs.getBigDecimal("total"));
				}, from, to);
		return from.datesUntil(to.plusDays(1)).map((date) -> {
			Totals totals = Totals.fromSums(sums.getOrDefault(date, Map.of()));
			return new Day(date, totals.totalOut(), totals.totalIn());
		}).toList();
	}

	/** 12 months up to the last month of the period, but not after this month. */
	private List<Month> months(Range range, LocalDate today) {
		YearMonth last = YearMonth.from(range.to().isAfter(today) ? today : range.to());
		YearMonth first = last.minusMonths(MONTHS - 1);
		Map<String, Map<String, BigDecimal>> sums = new HashMap<>();
		this.jdbc.query("SELECT to_char(t.date, 'YYYY-MM') AS month, t.type, sum(t.amount) AS total FROM transactions t "
				+ "WHERE " + LIVE_BETWEEN + " GROUP BY 1, 2", (rs) -> {
					sums.computeIfAbsent(rs.getString("month"), (k) -> new HashMap<>())
						.put(rs.getString("type"), rs.getBigDecimal("total"));
				}, first.atDay(1), last.atEndOfMonth());
		List<Month> months = new ArrayList<>();
		for (int i = 0; i < MONTHS; i++) {
			String month = first.plusMonths(i).toString();
			Totals totals = Totals.fromSums(sums.getOrDefault(month, Map.of()));
			months.add(new Month(month, totals.totalOut(), totals.totalIn()));
		}
		return months;
	}

	/** Money of one type per category (its own, not rolled up to the main one), biggest first. */
	private List<CategorySum> categories(String type, Range range, Range previous) {
		return this.jdbc.query("""
				SELECT c.id, c.name, c.icon, p.name AS parent_name, s.total, s.previous_total
				FROM (SELECT t.category_id,
				             sum(t.amount) FILTER (WHERE t.date >= ?) AS total,
				             coalesce(sum(t.amount) FILTER (WHERE t.date <= ?), 0) AS previous_total
				      FROM transactions t
				      WHERE t.deleted_at IS NULL AND t.type = ?
				        AND (t.date BETWEEN ? AND ? OR t.date BETWEEN ? AND ?)
				      GROUP BY t.category_id) s
				JOIN categories c ON c.id = s.category_id
				LEFT JOIN categories p ON p.id = c.parent_id
				WHERE s.total > 0
				ORDER BY s.total DESC, lower(c.name), c.id""",
				(rs, n) -> new CategorySum(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("icon"),
						rs.getString("parent_name"), Totals.money(rs.getBigDecimal("total")),
						Totals.money(rs.getBigDecimal("previous_total"))),
				range.from(), previous.to(), type, range.from(), range.to(), previous.from(), previous.to());
	}

	private record CategorySum(UUID id, String name, String icon, String parentName, String total,
			String previousTotal) {
	}

	/** The largest expenses, biggest first (ties: newest first, like the list). */
	private List<BigExpense> biggest(Range range) {
		List<BigRow> rows = this.jdbc.query("""
				SELECT t.id, t.description, t.date, t.amount, c.name, c.icon, p.name AS parent_name,
				       t.website, c.website AS category_website, p.website AS parent_website
				FROM transactions t
				JOIN categories c ON c.id = t.category_id
				LEFT JOIN categories p ON p.id = c.parent_id
				WHERE t.deleted_at IS NULL AND t.type = 'EXPENSE' AND t.date BETWEEN ? AND ?
				ORDER BY t.amount DESC, t.date DESC, t.created_at DESC, t.id
				LIMIT ?""", (rs, n) -> {
			String description = rs.getString("description");
			String category = rs.getString("name");
			return new BigRow(rs.getObject("id", UUID.class), description.isBlank() ? category : description,
					rs.getObject("date", LocalDate.class), Totals.money(rs.getBigDecimal("amount")), category,
					rs.getString("parent_name"), rs.getString("icon"), new String[] { rs.getString("website"),
							rs.getString("category_website"), rs.getString("parent_website") });
		}, range.from(), range.to(), BIGGEST);
		Map<String, List<String>> logoUrls = this.logos.logoUrls(
				rows.stream().flatMap((row) -> Stream.of(row.websites())).filter(Objects::nonNull).distinct().toList());
		return rows.stream()
			.map((row) -> new BigExpense(row.id(), row.title(), row.date(), row.amount(), row.categoryName(),
					row.parentName(), LogoService.chain(logoUrls, row.websites()), row.icon()))
			.toList();
	}

	/** @param websites its own, the category's, the main category's (each may be null) */
	private record BigRow(UUID id, String title, LocalDate date, String amount, String categoryName,
			String parentName, String icon, String[] websites) {
	}

	/** Expenses per person who added them, biggest first. Everyone sees it. */
	private List<MemberSpend> members(Range range) {
		Map<UUID, User> people = new HashMap<>();
		this.users.findAll().forEach((u) -> people.put(u.getId(), u));
		return this.jdbc.query("SELECT t.created_by, sum(t.amount) AS total FROM transactions t WHERE " + LIVE_BETWEEN
				+ " AND t.type = 'EXPENSE' GROUP BY t.created_by ORDER BY total DESC, t.created_by", (rs, n) -> {
					User user = people.get(rs.getObject("created_by", UUID.class));
					return new MemberSpend(new UserRef(user.getId(), user.displayName(), user.avatarSeed()),
							Totals.money(rs.getBigDecimal("total")));
				}, range.from(), range.to());
	}

	private Coming coming(LocalDate today) {
		LocalDate to = today.plusDays(COMING_DAYS);
		List<ComingItem> repeats = this.recurring.coming(today, to);
		List<ComingItem> cuts = this.balances.coming(today, to);
		List<ComingItem> items = new ArrayList<>(repeats);
		items.addAll(cuts);
		// Stable: on the same day repeats come first, and the cuts of a balance keep their order.
		items.sort(Comparator.comparing(ComingItem::date));
		return new Coming(today, to, sum(repeats), sum(cuts), items);
	}

	private static String sum(List<ComingItem> items) {
		return Totals.money(
				items.stream().map((item) -> new BigDecimal(item.amount())).reduce(BigDecimal.ZERO, BigDecimal::add));
	}

	private static DashboardPeriod period(String text) {
		if (text == null || text.isBlank()) {
			return DashboardPeriod.MONTH;
		}
		try {
			return DashboardPeriod.valueOf(text);
		}
		catch (IllegalArgumentException ex) {
			throw invalid("period: must be MONTH, QUARTER or YEAR");
		}
	}

	private static boolean hasText(String text) {
		return text != null && !text.isBlank();
	}

	private static Range freeRange(String fromText, String toText, LocalDate today) {
		if (!hasText(fromText) || !hasText(toText)) {
			throw invalid("from, to: both are needed");
		}
		Range range = new Range(day("from", fromText), day("to", toText));
		if (range.to().isBefore(range.from())) {
			throw invalid("to: must not be before from");
		}
		if (range.to().isAfter(today)) {
			throw invalid("to: must not be after today");
		}
		return range;
	}

	private static LocalDate day(String name, String text) {
		LocalDate date;
		try {
			date = LocalDate.parse(text);
		}
		catch (DateTimeParseException ex) {
			throw invalid(name + ": must be a real date like 2026-03-31");
		}
		if (date.getYear() < MIN_YEAR) {
			throw invalid(name + ": must be " + MIN_YEAR + " or later");
		}
		return date;
	}

	private static LocalDate date(String text, LocalDate today) {
		if (!hasText(text)) {
			return today;
		}
		LocalDate date = day("date", text);
		if (date.isAfter(today.plusYears(1))) {
			throw invalid("date: this period has not started yet"); // also keeps huge years out of the date math
		}
		return date;
	}

	private static ApiException invalid(String message) {
		return new ApiException(HttpStatus.BAD_REQUEST, "validation_error", message);
	}

}
