package com.nordencapital.spine.balance;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.nordencapital.spine.alert.AlertService;
import com.nordencapital.spine.auth.AuthUser;
import com.nordencapital.spine.balance.BalanceApi.Balance;
import com.nordencapital.spine.balance.BalanceApi.BalanceDetail;
import com.nordencapital.spine.balance.BalanceApi.BalanceList;
import com.nordencapital.spine.balance.BalanceApi.BalanceRequest;
import com.nordencapital.spine.balance.BalanceApi.FixRequest;
import com.nordencapital.spine.balance.BalanceApi.HistoryItem;
import com.nordencapital.spine.balance.BalanceApi.RechargeRequest;
import com.nordencapital.spine.balance.BalanceApi.Summary;
import com.nordencapital.spine.category.Category;
import com.nordencapital.spine.category.CategoryRepository;
import com.nordencapital.spine.category.CategoryService;
import com.nordencapital.spine.common.ApiException;
import com.nordencapital.spine.common.CategoryKinds;
import com.nordencapital.spine.common.Money;
import com.nordencapital.spine.common.Recurrence;
import com.nordencapital.spine.common.Totals;
import com.nordencapital.spine.common.Websites;
import com.nordencapital.spine.logo.LogoService;
import com.nordencapital.spine.transaction.CommentService;
import com.nordencapital.spine.transaction.TransactionRequest;
import com.nordencapital.spine.transaction.TransactionResponse;
import com.nordencapital.spine.transaction.TransactionResponse.CategoryRef;
import com.nordencapital.spine.transaction.TransactionResponse.UserRef;
import com.nordencapital.spine.transaction.TransactionService;
import com.nordencapital.spine.user.Actors;
import com.nordencapital.spine.user.Avatars;
import com.nordencapital.spine.user.Role;
import com.nordencapital.spine.user.User;
import com.nordencapital.spine.user.UserRepository;

/**
 * Balances (company space): prepaid accounts a service takes money from on a schedule.
 * Spine does not know the real balance: it guesses it from the last start point (create,
 * recharge or fix) and the cut dates since. Everyone active in the company (owner and
 * members) reads, adds, edits, recharges, fixes and deletes (user decision 2026-11-15).
 * Delete moves to the trash; only the OWNER sees the trash and restores.
 * "Today" is the company day, in Morocco time.
 */
@Service
public class BalanceService {

	public static final String BALANCE_LOW = "BALANCE_LOW";

	public static final String BALANCE_SOON = "BALANCE_SOON";

	public static final String BALANCE_EMPTY = "BALANCE_EMPTY";

	/** The company day. */
	static final ZoneId ZONE = ZoneId.of("Africa/Casablanca");

	private static final Pattern MONEY_OR_ZERO = Pattern.compile(Money.PATTERN);

	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH);

	private static final String COLUMNS = "id, name, website, category_id, cut, repeat_unit, repeat_every, anchor_date, "
			+ "low_limit, warn_days, note, start_amount, start_date, start_seq, created_by, created_at, updated_by, "
			+ "updated_at, deleted_at, deleted_by";

	private static final Logger logger = LoggerFactory.getLogger(BalanceService.class);

	private final JdbcTemplate jdbc;

	private final CategoryRepository categories;

	private final CategoryService categoryService;

	private final UserRepository users;

	private final LogoService logos;

	private final AlertService alerts;

	private final TransactionService transactions;

	private final CommentService comments;

	private final Actors actors;

	private final TransactionTemplate transaction;

	private final Clock clock;

	public BalanceService(JdbcTemplate jdbc, CategoryRepository categories, CategoryService categoryService,
			UserRepository users, LogoService logos, AlertService alerts, TransactionService transactions,
			CommentService comments, Actors actors, TransactionTemplate transaction, Clock clock) {
		this.jdbc = jdbc;
		this.categories = categories;
		this.categoryService = categoryService;
		this.users = users;
		this.logos = logos;
		this.alerts = alerts;
		this.transactions = transactions;
		this.comments = comments;
		this.actors = actors;
		this.transaction = transaction;
		this.clock = clock;
	}

	// ---- reading (everyone) ----

	/** All balances, most urgent first, with the summary. */
	@Transactional(readOnly = true)
	public BalanceList list(AuthUser principal) {
		User viewer = this.actors.active(principal);
		List<Row> rows = this.jdbc.query("SELECT " + COLUMNS + " FROM balances WHERE deleted_at IS NULL",
				BalanceService::map);
		Views views = views(rows, viewer);
		List<Balance> items = new ArrayList<>(rows.stream().map(views::balance).toList());
		items.sort(URGENT_FIRST);
		BigDecimal perMonth = BigDecimal.ZERO.setScale(2);
		int red = 0;
		int amber = 0;
		for (Balance item : items) {
			perMonth = perMonth.add(new BigDecimal(item.perMonth()));
			red += "RED".equals(item.urgency()) ? 1 : 0;
			amber += "AMBER".equals(item.urgency()) ? 1 : 0;
		}
		return new BalanceList(new Summary(items.size(), Totals.money(perMonth), red + amber, red, amber), items);
	}

	/**
	 * One balance with its history. In the trash: the OWNER only (members get 404, like
	 * repeat expenses).
	 * @throws ApiException 404 {@code balance_not_found}
	 */
	@Transactional(readOnly = true)
	public BalanceDetail get(AuthUser principal, UUID id) {
		User viewer = this.actors.active(principal);
		Row row = anyRow(id, false);
		if (row.deletedAt() != null && viewer.getRole() != Role.OWNER) {
			throw notFound();
		}
		List<EventRow> events = this.jdbc.query("SELECT id, kind, event_date, amount, guess_before, start_after, "
				+ "transaction_id, user_id FROM balance_events WHERE balance_id = ? ORDER BY event_date, created_at, id",
				(rs, n) -> new EventRow(rs.getString("kind"), rs.getDate("event_date").toLocalDate(),
						rs.getBigDecimal("amount"), rs.getBigDecimal("guess_before"), rs.getBigDecimal("start_after"),
						rs.getObject("transaction_id", UUID.class), rs.getObject("user_id", UUID.class)),
				id);
		Set<UUID> userIds = new HashSet<>();
		events.forEach((e) -> userIds.add(e.userId()));
		Views views = views(List.of(row), viewer, userIds);
		return new BalanceDetail(views.balance(row), history(row, events, today(), views));
	}

	/**
	 * Newest first: the events, and between them the cuts Spine guessed (grouped). DELETED
	 * and RESTORED lines are not a start point: the cuts go on across them (the guess goes
	 * on while in the trash), split in two groups.
	 */
	private static List<HistoryItem> history(Row row, List<EventRow> events, LocalDate today, Views views) {
		BalanceMath math = row.math();
		List<HistoryItem> items = new ArrayList<>();
		BigDecimal start = null;
		LocalDate startDate = null;
		for (int i = 0; i < events.size(); i++) {
			EventRow e = events.get(i);
			boolean startPoint = e.startAfter() != null;
			if (startPoint) {
				start = e.startAfter();
				startDate = e.date();
			}
			items.add(new HistoryItem(e.kind(), e.date(), money(e.amount()), money(e.guessBefore()),
					money(e.startAfter()), e.transactionId(), views.user(e.userId()), null, null, null, null, null));
			if (start == null) {
				continue;
			}
			LocalDate to = (i + 1 < events.size()) ? events.get(i + 1).date() : today;
			long count = math.cutsBetween(e.date(), to);
			if (count > 0) {
				// Never more than what was left (= cut × count, capped at the guess then).
				BigDecimal total = math.guess(start, startDate, row.cut(), e.date())
					.subtract(math.guess(start, startDate, row.cut(), to));
				if (startPoint || total.signum() > 0) {
					LocalDate first = math.nextCutAfter(e.date());
					LocalDate last = math.cut(math.firstAfter(to) - 1);
					items.add(new HistoryItem("CUTS", last, null, null, null, null, null, count, first, last,
							Totals.money(row.cut()), Totals.money(total)));
				}
			}
		}
		Collections.reverse(items);
		return items;
	}

	private static String money(BigDecimal value) {
		return (value != null) ? Totals.money(value) : null;
	}

	// ---- changes (everyone active in the company) ----

	/**
	 * The start amount is the first top-up: one company expense ("<name> recharge", the
	 * balance's category and website, the proof files, on the top-up date), like recharge.
	 * The start point is that date. All or nothing.
	 * @throws ApiException 400 {@code validation_error}, {@code proof_required},
	 * {@code future_date}
	 */
	@Transactional
	public BalanceDetail create(AuthUser principal, BalanceRequest request) {
		User actor = this.actors.active(principal);
		LocalDate today = today();
		Valid valid = check(request, null, today);
		if (request.startAmount() == null) {
			throw invalid("startAmount: the first top-up is required");
		}
		BigDecimal start = Money.parse("startAmount", request.startAmount());
		LocalDate date = (request.date() != null && !request.date().isBlank()) ? Recurrence.parseDate(request.date())
				: today;
		if (date.isAfter(today)) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "future_date", "The date cannot be in the future");
		}
		TransactionResponse expense = this.transactions.create(principal,
				new TransactionRequest("EXPENSE", Totals.money(start), date.toString(), request.name() + " recharge",
						request.categoryId(), request.fileIds(), valid.website(), true, null));
		UUID id = UUID.randomUUID();
		Timestamp now = Timestamp.from(this.clock.instant());
		this.jdbc.update("INSERT INTO balances (id, name, website, category_id, cut, repeat_unit, repeat_every, "
				+ "anchor_date, low_limit, warn_days, note, start_amount, start_date, start_seq, created_by, created_at, "
				+ "updated_by, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?)", id,
				request.name(), valid.website(), request.categoryId(), valid.cut(), request.unit(), request.every(),
				Date.valueOf(valid.anchor()), valid.lowLimit(), valid.warnDays(), valid.note(), start,
				Date.valueOf(date), actor.getId(), now, actor.getId(), now);
		event(id, "CREATED", date, start, null, start, expense.id(), actor.getId());
		this.logos.prefetch(valid.website());
		checkAlerts(id);
		return get(principal, id);
	}

	/**
	 * Full replace (the amount is changed with fix, not here). When the cut, how often or
	 * the next cut changes, the guess of today becomes the new start (so the past is not
	 * counted again with the new numbers).
	 * @throws ApiException 404 {@code balance_not_found}, 400 {@code validation_error}
	 */
	@Transactional
	public BalanceDetail update(AuthUser principal, UUID id, BalanceRequest request) {
		User actor = this.actors.active(principal);
		Row row = row(id, true);
		LocalDate today = today();
		Valid valid = check(request, row, today);
		BigDecimal start = row.startAmount();
		LocalDate startDate = row.startDate();
		boolean planChanged = !row.unit().equals(request.unit()) || row.every() != request.every()
				|| row.cut().compareTo(valid.cut()) != 0 || !row.anchor().equals(valid.anchor());
		if (planChanged && today.isAfter(row.startDate())) {
			start = row.math().guess(row.startAmount(), row.startDate(), row.cut(), today);
			startDate = today;
		}
		this.jdbc.update("UPDATE balances SET name = ?, website = ?, category_id = ?, cut = ?, repeat_unit = ?, "
				+ "repeat_every = ?, anchor_date = ?, low_limit = ?, warn_days = ?, note = ?, start_amount = ?, "
				+ "start_date = ?, updated_by = ?, updated_at = ? WHERE id = ?", request.name(), valid.website(),
				request.categoryId(), valid.cut(), request.unit(), request.every(), Date.valueOf(valid.anchor()),
				valid.lowLimit(), valid.warnDays(), valid.note(), start, Date.valueOf(startDate), actor.getId(),
				Timestamp.from(this.clock.instant()), id);
		this.logos.prefetch(valid.website());
		checkAlerts(id);
		return get(principal, id);
	}

	/**
	 * Moves the balance to the trash (user decision 2026-11-15): hidden from the list, the
	 * dashboard card, the job and the alerts; its alerts go. Anyone in the company; only the
	 * OWNER sees the trash and restores. Its history and the recharge expenses stay.
	 * @throws ApiException 404 {@code balance_not_found} (also when already in the trash)
	 */
	@Transactional
	public void delete(AuthUser principal, UUID id) {
		User actor = this.actors.active(principal);
		Row row = row(id, true);
		LocalDate today = today();
		this.jdbc.update("DELETE FROM notifications WHERE dedupe_key LIKE ?", "balance:" + id + ":%");
		this.jdbc.update("UPDATE balances SET deleted_at = ?, deleted_by = ? WHERE id = ? AND deleted_at IS NULL",
				Timestamp.from(this.clock.instant()), actor.getId(), id);
		event(id, "DELETED", today, null, row.math().guess(row.startAmount(), row.startDate(), row.cut(), today), null,
				null, actor.getId());
	}

	// ---- the trash (OWNER) ----

	/** The trash (OWNER), last trashed first. @throws ApiException 403 {@code forbidden} */
	@Transactional(readOnly = true)
	public List<Balance> trashList(AuthUser principal) {
		User owner = this.actors.owner(principal);
		List<Row> rows = this.jdbc.query(
				"SELECT " + COLUMNS + " FROM balances WHERE deleted_at IS NOT NULL ORDER BY deleted_at DESC, id",
				BalanceService::map);
		Views views = views(rows, owner);
		return rows.stream().map(views::balance).toList();
	}

	/**
	 * Takes a balance out of the trash (OWNER), with its settings and history. The guess goes
	 * on from its start point (the cuts while in the trash count). Not in the trash: no change.
	 * @throws ApiException 403 {@code forbidden}, 404 {@code balance_not_found}
	 */
	@Transactional
	public BalanceDetail restore(AuthUser principal, UUID id) {
		User owner = this.actors.owner(principal);
		Row row = anyRow(id, true);
		if (row.deletedAt() != null) {
			LocalDate today = today();
			this.jdbc.update("UPDATE balances SET deleted_at = NULL, deleted_by = NULL WHERE id = ?", id);
			event(id, "RESTORED", today, null, row.math().guess(row.startAmount(), row.startDate(), row.cut(), today),
					null, null, owner.getId());
			checkAlerts(id);
		}
		return get(principal, id);
	}

	/**
	 * Recharge: one company expense (amount, date, the balance's category and website,
	 * "<name> recharge", the proof files) and a new start point = guess on that date +
	 * amount. All or nothing.
	 * @throws ApiException 404 {@code balance_not_found}, 400 {@code validation_error},
	 * {@code proof_required}, {@code future_date}
	 */
	@Transactional
	public BalanceDetail recharge(AuthUser principal, UUID id, RechargeRequest request) {
		User actor = this.actors.active(principal);
		Row row = row(id, true);
		BigDecimal amount = Money.parse("amount", request.amount());
		LocalDate date = Recurrence.parseDate(request.date());
		if (date.isBefore(row.startDate())) {
			throw invalid("date: must not be before " + row.startDate() + " (the last recharge or fix)");
		}
		TransactionResponse expense = this.transactions.create(principal,
				new TransactionRequest("EXPENSE", Totals.money(amount), date.toString(), row.name() + " recharge",
						row.categoryId(), request.fileIds(), row.website(), true, null));
		BigDecimal before = row.math().guess(row.startAmount(), row.startDate(), row.cut(), date);
		BigDecimal after = before.add(amount);
		if (after.compareTo(Money.MAX) > 0) {
			throw invalid("amount: the balance would be too big");
		}
		newStart(row, after, date, actor);
		event(id, "RECHARGE", date, amount, before, after, expense.id(), actor.getId());
		String note = (request.note() != null) ? request.note().strip() : "";
		if (!note.isEmpty()) {
			this.comments.add(principal, expense.id(), note);
		}
		checkAlerts(id);
		return get(principal, id);
	}

	/**
	 * Fix the real balance: new start point = the typed amount, today. No expense.
	 * @throws ApiException 404 {@code balance_not_found}, 400 {@code validation_error}
	 */
	@Transactional
	public BalanceDetail fix(AuthUser principal, UUID id, FixRequest request) {
		User actor = this.actors.active(principal);
		Row row = row(id, true);
		BigDecimal amount = moneyOrZero("amount", request.amount());
		LocalDate today = today();
		BigDecimal before = row.math().guess(row.startAmount(), row.startDate(), row.cut(), today);
		newStart(row, amount, today, actor);
		event(id, "FIX", today, amount, before, amount, null, actor.getId());
		checkAlerts(id);
		return get(principal, id);
	}

	private void newStart(Row row, BigDecimal start, LocalDate date, User actor) {
		this.jdbc.update("UPDATE balances SET start_amount = ?, start_date = ?, start_seq = start_seq + 1, "
				+ "updated_by = ?, updated_at = ? WHERE id = ?", start, Date.valueOf(date), actor.getId(),
				Timestamp.from(this.clock.instant()), row.id());
		// The alerts of the old start point are handled.
		this.jdbc.update("UPDATE notifications SET read_at = coalesce(read_at, ?) WHERE dedupe_key LIKE ?",
				Timestamp.from(this.clock.instant()), alertPrefix(row.id(), row.startSeq()) + "%");
	}

	private void event(UUID balanceId, String kind, LocalDate date, BigDecimal amount, BigDecimal guessBefore,
			BigDecimal startAfter, UUID transactionId, UUID userId) {
		this.jdbc.update("INSERT INTO balance_events (id, balance_id, kind, event_date, amount, guess_before, "
				+ "start_after, transaction_id, user_id, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
				UUID.randomUUID(), balanceId, kind, Date.valueOf(date), amount, guessBefore, startAfter, transactionId,
				userId, Timestamp.from(this.clock.instant()));
	}

	// ---- alerts ----

	/**
	 * Every hour (Morocco day): the balance alerts, each once per start point. Safe to run
	 * again (dedupe keys).
	 */
	@Scheduled(initialDelayString = "PT3M", fixedDelayString = "PT1H")
	public void runAlerts() {
		for (UUID id : this.jdbc.queryForList("SELECT id FROM balances WHERE deleted_at IS NULL", UUID.class)) {
			try {
				this.transaction.executeWithoutResult((status) -> checkAlerts(id));
			}
			catch (RuntimeException ex) {
				logger.error("Balance {} alerts failed: {}", id, ex.getMessage());
			}
		}
	}

	/**
	 * COMPANY alerts to everyone: BALANCE_EMPTY (guess is $0), else BALANCE_LOW (under the
	 * low limit) and BALANCE_SOON (empty within the warn days). None for a balance in the trash.
	 * @return how many alerts were added (all people)
	 */
	int checkAlerts(UUID id) {
		Row row = this.jdbc
			.query("SELECT " + COLUMNS + " FROM balances WHERE id = ? AND deleted_at IS NULL", BalanceService::map, id)
			.stream()
			.findFirst()
			.orElse(null);
		if (row == null) {
			return 0;
		}
		LocalDate today = today();
		State state = state(row, today);
		String key = alertPrefix(id, row.startSeq());
		String link = "/balances/" + id;
		if (state.guess().signum() <= 0) {
			return this.alerts.addForCompany(BALANCE_EMPTY, row.name() + " is empty",
					"Spine guesses $0.00 since " + DAY.format(state.emptyDate()) + ". Recharge it.", link, key + "empty");
		}
		int added = 0;
		if (row.lowLimit() != null && state.guess().compareTo(row.lowLimit()) < 0) {
			added += this.alerts.addForCompany(BALANCE_LOW, row.name() + " is below $" + Totals.money(row.lowLimit()),
					"Guessed balance: $" + Totals.money(state.guess()) + ".", link, key + "low");
		}
		if (state.daysLeft() != null && state.daysLeft() <= row.warnDays()) {
			added += this.alerts.addForCompany(BALANCE_SOON,
					row.name() + " runs out in " + state.daysLeft() + ((state.daysLeft() == 1) ? " day" : " days"),
					"Around " + DAY.format(state.emptyDate()) + ". Guessed balance: $" + Totals.money(state.guess())
							+ ".",
					link, key + "soon");
		}
		return added;
	}

	private static String alertPrefix(UUID id, int startSeq) {
		return "balance:" + id + ":" + startSeq + ":";
	}

	// ---- helpers ----

	LocalDate today() {
		return LocalDate.now(this.clock.withZone(ZONE));
	}

	static State state(Row row, LocalDate today) {
		BalanceMath math = row.math();
		BigDecimal guess = math.guess(row.startAmount(), row.startDate(), row.cut(), today);
		LocalDate empty = math.emptyDate(row.startAmount(), row.startDate(), row.cut());
		LocalDate low = (row.lowLimit() != null)
				? math.belowLimitDate(row.startAmount(), row.startDate(), row.cut(), row.lowLimit()) : null;
		Long daysLeft = (empty != null) ? ChronoUnit.DAYS.between(today, empty) : null;
		int percent = (row.startAmount().signum() > 0) ? guess.multiply(BigDecimal.valueOf(100))
			.divide(row.startAmount(), 0, java.math.RoundingMode.HALF_UP)
			.intValue() : 0;
		return new State(guess, empty, low, daysLeft, math.nextCutAfter(today), math.perMonth(row.cut()), percent,
				BalanceMath.urgency(guess, row.cut(), row.lowLimit(), empty, row.warnDays(), today));
	}

	private Valid check(BalanceRequest request, Row existing, LocalDate today) {
		BigDecimal cut = Money.parse("cut", request.cut());
		if (BalanceMath.TIMES_A_MONTH.equals(request.unit())) {
			if (request.every() < 1 || request.every() > 31) {
				throw invalid("every: TIMES_A_MONTH must be 1 to 31");
			}
		}
		else {
			Recurrence.check(request.unit(), request.every());
		}
		Category category = this.categories.findById(request.categoryId())
			.orElseThrow(() -> invalid("categoryId: unknown category"));
		boolean keepsOld = existing != null && existing.categoryId().equals(category.getId());
		if (!keepsOld && !this.categoryService.isPickable(category)) {
			throw invalid("categoryId: this category (or its parent) is archived");
		}
		CategoryKinds.checkFits(category.getKind(), "EXPENSE");
		BigDecimal lowLimit = (request.lowLimit() != null && !request.lowLimit().isBlank())
				? moneyOrZero("lowLimit", request.lowLimit()) : null;
		if (lowLimit != null && lowLimit.compareTo(cut) < 0) {
			throw invalid("lowLimit: must be at least the cut");
		}
		int warnDays = (request.warnDays() != null) ? request.warnDays() : 7;
		if (warnDays < 0 || warnDays > 365) {
			throw invalid("warnDays: must be 0 to 365");
		}
		String note = (request.note() != null && !request.note().isBlank()) ? request.note().strip() : null;
		return new Valid(cut, Websites.normalize(request.website()), anchor(request, existing, today), lowLimit,
				warnDays, note);
	}

	/**
	 * The first cut date of the series. Empty = keep the series (edit, same how often) or
	 * one step after today. When the date sent is the next cut the series already has,
	 * the series is kept (no drift).
	 */
	private static LocalDate anchor(BalanceRequest request, Row existing, LocalDate today) {
		boolean sameRepeat = existing != null && existing.unit().equals(request.unit())
				&& existing.every() == request.every();
		if (request.nextCut() == null || request.nextCut().isBlank()) {
			return sameRepeat ? existing.anchor() : BalanceMath.oneStepAfter(request.unit(), request.every(), today);
		}
		LocalDate next = Recurrence.parseDate(request.nextCut());
		if (sameRepeat && (next.equals(existing.anchor()) || next.equals(existing.math().nextCutAfter(today)))) {
			return existing.anchor();
		}
		if (!next.isAfter(today)) {
			throw invalid("nextCut: must be after today");
		}
		if (next.isAfter(today.plusYears(5))) {
			throw invalid("nextCut: must be within 5 years");
		}
		return next;
	}

	/** Money that may be 0 (balance now, fix, low limit). */
	private static BigDecimal moneyOrZero(String field, String text) {
		if (text != null && MONEY_OR_ZERO.matcher(text).matches() && new BigDecimal(text).signum() == 0) {
			return BigDecimal.ZERO.setScale(2);
		}
		return Money.parse(field, text);
	}

	/** A balance not in the trash. @throws ApiException 404 {@code balance_not_found} */
	private Row row(UUID id, boolean lock) {
		Row row = anyRow(id, lock);
		if (row.deletedAt() != null) {
			throw notFound();
		}
		return row;
	}

	/** A balance, in the trash or not. @throws ApiException 404 {@code balance_not_found} */
	private Row anyRow(UUID id, boolean lock) {
		return this.jdbc.query("SELECT " + COLUMNS + " FROM balances WHERE id = ?" + (lock ? " FOR UPDATE" : ""),
				BalanceService::map, id)
			.stream()
			.findFirst()
			.orElseThrow(BalanceService::notFound);
	}

	private static ApiException notFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "balance_not_found", "Balance not found");
	}

	private Views views(List<Row> rows, User viewer) {
		return views(rows, viewer, Set.of());
	}

	/** Categories (with parents), logos and people for these rows, loaded at once. */
	private Views views(List<Row> rows, User viewer, Set<UUID> moreUsers) {
		Map<UUID, Category> byId = new HashMap<>();
		this.categories.findAllById(rows.stream().map(Row::categoryId).distinct().toList())
			.forEach((c) -> byId.put(c.getId(), c));
		this.categories.findAllById(byId.values().stream().map(Category::getParentId).filter(Objects::nonNull).toList())
			.forEach((c) -> byId.put(c.getId(), c));
		List<String> domains = new ArrayList<>();
		rows.forEach((row) -> domains.add(row.website()));
		byId.values().forEach((c) -> domains.add(c.getWebsite()));
		domains.removeIf(Objects::isNull);
		Set<UUID> userIds = new HashSet<>(moreUsers);
		rows.forEach((row) -> {
			userIds.add(row.createdBy());
			userIds.add(row.updatedBy());
			userIds.add(row.deletedBy());
		});
		userIds.remove(null);
		Map<UUID, User> people = new HashMap<>();
		this.users.findAllById(userIds).forEach((u) -> people.put(u.getId(), u));
		// Everyone active in the company may change any balance (actors.active checked the viewer).
		return new Views(byId, this.logos.logoUrls(domains), people, true, today());
	}

	private static ApiException invalid(String message) {
		return new ApiException(HttpStatus.BAD_REQUEST, "validation_error", message);
	}

	private static Row map(ResultSet rs, int rowNum) throws SQLException {
		return new Row(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("website"),
				rs.getObject("category_id", UUID.class), rs.getBigDecimal("cut"), rs.getString("repeat_unit"),
				rs.getInt("repeat_every"), rs.getDate("anchor_date").toLocalDate(), rs.getBigDecimal("low_limit"),
				rs.getInt("warn_days"), rs.getString("note"), rs.getBigDecimal("start_amount"),
				rs.getDate("start_date").toLocalDate(), rs.getInt("start_seq"), rs.getObject("created_by", UUID.class),
				rs.getTimestamp("created_at").toInstant(), rs.getObject("updated_by", UUID.class),
				rs.getTimestamp("updated_at").toInstant(),
				(rs.getTimestamp("deleted_at") != null) ? rs.getTimestamp("deleted_at").toInstant() : null,
				rs.getObject("deleted_by", UUID.class));
	}

	private static final Map<String, Integer> URGENCY_ORDER = Map.of("RED", 0, "AMBER", 1, "GREEN", 2);

	/** RED, then AMBER, then GREEN; then the soonest empty date; then the name. */
	static final Comparator<Balance> URGENT_FIRST = Comparator
		.comparing((Balance b) -> URGENCY_ORDER.getOrDefault(b.urgency(), 3))
		.thenComparing(Balance::emptyDate, Comparator.nullsLast(Comparator.naturalOrder()))
		.thenComparing(Balance::name, String.CASE_INSENSITIVE_ORDER);

	record Row(UUID id, String name, String website, UUID categoryId, BigDecimal cut, String unit, int every,
			LocalDate anchor, BigDecimal lowLimit, int warnDays, String note, BigDecimal startAmount,
			LocalDate startDate, int startSeq, UUID createdBy, Instant createdAt, UUID updatedBy, Instant updatedAt,
			Instant deletedAt, UUID deletedBy) {

		BalanceMath math() {
			return new BalanceMath(this.unit, this.every, this.anchor);
		}

	}

	record State(BigDecimal guess, LocalDate emptyDate, LocalDate belowLimitDate, Long daysLeft, LocalDate nextCut,
			BigDecimal perMonth, int percent, String urgency) {
	}

	private record EventRow(String kind, LocalDate date, BigDecimal amount, BigDecimal guessBefore,
			BigDecimal startAfter, UUID transactionId, UUID userId) {
	}

	private record Valid(BigDecimal cut, String website, LocalDate anchor, BigDecimal lowLimit, int warnDays,
			String note) {
	}

	private record Views(Map<UUID, Category> categories, Map<String, List<String>> logoUrls, Map<UUID, User> people,
			boolean canEdit, LocalDate today) {

		CategoryRef category(Row row) {
			Category c = this.categories.get(row.categoryId());
			return (c != null)
					? new CategoryRef(c.getId(), c.getName(), c.getIcon(), c.isArchived(), c.getParentId(), c.getKind())
					: null;
		}

		/** Own website logo, then the category's, then the parent's (like transactions). */
		List<String> logoUrls(Row row) {
			Category c = this.categories.get(row.categoryId());
			Category parent = (c != null && c.getParentId() != null) ? this.categories.get(c.getParentId()) : null;
			return LogoService.chain(this.logoUrls, row.website(), (c != null) ? c.getWebsite() : null,
					(parent != null) ? parent.getWebsite() : null);
		}

		UserRef user(UUID id) {
			if (id == null) {
				return null;
			}
			User u = this.people.get(id);
			return new UserRef(id, (u != null) ? u.displayName() : null,
					(u != null) ? u.avatarSeed() : Avatars.seed(id, null));
		}

		Balance balance(Row row) {
			State s = state(row, this.today);
			return new Balance(row.id(), row.name(), row.website(), logoUrls(row), category(row),
					Totals.money(row.cut()), row.unit(), row.every(), s.nextCut(),
					(row.lowLimit() != null) ? Totals.money(row.lowLimit()) : null, row.warnDays(), row.note(),
					Totals.money(row.startAmount()), row.startDate(), Totals.money(s.guess()), s.percent(),
					Totals.money(s.perMonth()), s.emptyDate(), s.daysLeft(), s.guess().signum() <= 0,
					s.belowLimitDate(), s.urgency(), user(row.createdBy()), row.createdAt(), user(row.updatedBy()),
					row.updatedAt(), this.canEdit, row.deletedAt(), user(row.deletedBy()));
		}

	}

}
