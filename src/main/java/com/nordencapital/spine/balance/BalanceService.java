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
import com.nordencapital.spine.balance.BalanceApi.Cut;
import com.nordencapital.spine.balance.BalanceApi.CutRequest;
import com.nordencapital.spine.balance.BalanceApi.FixRequest;
import com.nordencapital.spine.balance.BalanceApi.HistoryItem;
import com.nordencapital.spine.balance.BalanceApi.RechargeRequest;
import com.nordencapital.spine.balance.BalanceApi.Summary;
import com.nordencapital.spine.category.Category;
import com.nordencapital.spine.category.CategoryRepository;
import com.nordencapital.spine.category.CategoryService;
import com.nordencapital.spine.common.ApiException;
import com.nordencapital.spine.common.CategoryKinds;
import com.nordencapital.spine.common.ComingItem;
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
	public static final ZoneId ZONE = ZoneId.of("Africa/Casablanca");

	private static final Pattern MONEY_OR_ZERO = Pattern.compile(Money.PATTERN);

	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH);

	private static final String COLUMNS = "id, name, website, category_id, low_limit, remind_days, note, start_amount, "
			+ "start_date, start_seq, created_by, created_at, updated_by, updated_at, deleted_at, deleted_by";

	private static final String CUT_COLUMNS = "id, balance_id, position, label, amount, repeat_unit, repeat_every, "
			+ "anchor_date";

	/** Most cuts a balance may have. */
	static final int MAX_CUTS = 10;

	/** Longest cut label. */
	static final int LABEL_MAX = 60;

	/** The reminders when none are sent: 7, 3 and 1 days before empty. */
	static final List<Integer> DEFAULT_REMIND_DAYS = List.of(7, 3, 1);

	/** Most reminders a balance may have. */
	static final int MAX_REMINDERS = 5;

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
		List<Row> rows = withCuts(
				this.jdbc.query("SELECT " + COLUMNS + " FROM balances WHERE deleted_at IS NULL", BalanceService::map));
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
	 * Every cut from {@code today} to {@code to} (both included) of the balances not in the
	 * trash, per balance in date order (same day: cut order). A balance's cuts stop once its
	 * guess is 0; the one that empties it takes only what was left, like in the history.
	 */
	@Transactional(readOnly = true)
	public List<ComingItem> coming(LocalDate today, LocalDate to) {
		List<Row> rows = withCuts(this.jdbc.query(
				"SELECT " + COLUMNS + " FROM balances WHERE deleted_at IS NULL ORDER BY lower(name), id",
				BalanceService::map));
		Views views = views(rows, null);
		List<ComingItem> items = new ArrayList<>();
		for (Row row : rows) {
			// The guess of today already has today's cuts taken away: start from the end of yesterday.
			LocalDate after = row.startDate().isBefore(today) ? today.minusDays(1) : row.startDate();
			BigDecimal left = row.schedule().guess(row.startAmount(), row.startDate(), after);
			List<ComingCut> cuts = new ArrayList<>();
			for (CutRow cut : row.cuts()) {
				BalanceMath math = cut.math();
				long first = math.firstAfter(after);
				long count = math.cutsBetween(after, to);
				for (long k = 0; k < count; k++) {
					cuts.add(new ComingCut(math.cut(first + k), cut));
				}
			}
			cuts.sort(Comparator.comparing(ComingCut::date));
			CategoryRef category = views.category(row);
			for (ComingCut coming : cuts) {
				if (left.signum() <= 0) {
					break;
				}
				BigDecimal take = coming.cut().amount().min(left);
				left = left.subtract(take);
				items.add(new ComingItem(ComingItem.BALANCE_CUT, row.id(), row.name(), coming.cut().label(),
						coming.date(), Totals.money(take), views.logoUrls(row),
						(category != null) ? category.icon() : null));
			}
		}
		return items;
	}

	private record ComingCut(LocalDate date, CutRow cut) {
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
	 * Newest first: the events, and between them the cuts Spine guessed (grouped, one line
	 * per cut, with its label). DELETED and RESTORED lines are not a start point: the cuts go
	 * on across them (the guess goes on while in the trash), split in two groups.
	 */
	private static List<HistoryItem> history(Row row, List<EventRow> events, LocalDate today, Views views) {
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
					money(e.startAfter()), e.transactionId(), views.user(e.userId()), null, null, null, null, null, null,
					null));
			if (start == null) {
				continue;
			}
			LocalDate to = (i + 1 < events.size()) ? events.get(i + 1).date() : today;
			BigDecimal left = row.schedule().guess(start, startDate, e.date());
			items.addAll(cutLines(row.cuts(), e.date(), to, left, startPoint));
		}
		Collections.reverse(items);
		return items;
	}

	/**
	 * One CUTS line per cut with cut dates in (from, to], oldest last date first. The cut
	 * dates are taken in date order (same day: cut order) from what was left, so the totals
	 * never add up to more than that. A line with total 0 is only shown right after a
	 * start point.
	 */
	private static List<HistoryItem> cutLines(List<CutRow> cuts, LocalDate from, LocalDate to, BigDecimal left,
			boolean startPoint) {
		int n = cuts.size();
		long[] counts = new long[n];
		long[] next = new long[n];
		BigDecimal[] totals = new BigDecimal[n];
		for (int c = 0; c < n; c++) {
			BalanceMath math = cuts.get(c).math();
			counts[c] = math.cutsBetween(from, to);
			next[c] = math.firstAfter(from);
			totals[c] = BigDecimal.ZERO;
		}
		BigDecimal all = BigDecimal.ZERO;
		for (int c = 0; c < n; c++) {
			all = all.add(cuts.get(c).amount().multiply(BigDecimal.valueOf(counts[c])));
		}
		if (all.compareTo(left) <= 0) {
			// Nothing ran dry: each cut took all its dates.
			for (int c = 0; c < n; c++) {
				totals[c] = cuts.get(c).amount().multiply(BigDecimal.valueOf(counts[c]));
			}
		}
		else {
			// Walk the cut dates in order until nothing is left.
			long[] done = new long[n];
			while (left.signum() > 0) {
				int pick = -1;
				LocalDate date = null;
				for (int c = 0; c < n; c++) {
					if (done[c] < counts[c]) {
						LocalDate d = cuts.get(c).math().cut(next[c] + done[c]);
						if (date == null || d.isBefore(date)) {
							date = d;
							pick = c;
						}
					}
				}
				if (pick < 0) {
					break;
				}
				BigDecimal take = cuts.get(pick).amount().min(left);
				totals[pick] = totals[pick].add(take);
				left = left.subtract(take);
				done[pick]++;
			}
		}
		List<HistoryItem> lines = new ArrayList<>();
		for (int c = 0; c < n; c++) {
			if (counts[c] == 0 || !(startPoint || totals[c].signum() > 0)) {
				continue;
			}
			CutRow cut = cuts.get(c);
			LocalDate first = cut.math().cut(next[c]);
			LocalDate last = cut.math().cut(next[c] + counts[c] - 1);
			lines.add(new HistoryItem("CUTS", last, null, null, null, null, null, counts[c], first, last,
					Totals.money(cut.amount()), Totals.money(totals[c]), cut.id(), cut.label()));
		}
		lines.sort(Comparator.comparing(HistoryItem::date));
		return lines;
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
		this.jdbc.update("INSERT INTO balances (id, name, website, category_id, low_limit, remind_days, note, "
				+ "start_amount, start_date, start_seq, created_by, created_at, updated_by, updated_at) "
				+ "VALUES (?, ?, ?, ?, ?, ?::int[], ?, ?, ?, 1, ?, ?, ?, ?)", id, request.name(), valid.website(),
				request.categoryId(), valid.lowLimit(), pgArray(valid.remindDays()), valid.note(), start, Date.valueOf(date),
				actor.getId(), now, actor.getId(), now);
		saveCuts(id, List.of(), valid.cuts());
		event(id, "CREATED", date, start, null, start, expense.id(), actor.getId());
		this.logos.prefetch(valid.website());
		checkAlerts(id);
		return get(principal, id);
	}

	/**
	 * Full replace (the amount is changed with fix, not here). The cuts sent replace the
	 * cuts: one with the id of a cut keeps it (and its series), one without an id is new.
	 * When a cut is added, removed, or its amount, how often or next cut changes (not only
	 * its label), the guess of today becomes the new start (so the past is not counted again
	 * with the new numbers).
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
		if (planChanged(row.cuts(), valid.cuts()) && today.isAfter(row.startDate())) {
			start = row.schedule().guess(row.startAmount(), row.startDate(), today);
			startDate = today;
		}
		this.jdbc.update("UPDATE balances SET name = ?, website = ?, category_id = ?, low_limit = ?, "
				+ "remind_days = ?::int[], note = ?, start_amount = ?, start_date = ?, updated_by = ?, updated_at = ? "
				+ "WHERE id = ?",
				request.name(), valid.website(), request.categoryId(), valid.lowLimit(), pgArray(valid.remindDays()),
				valid.note(), start, Date.valueOf(startDate), actor.getId(), Timestamp.from(this.clock.instant()), id);
		saveCuts(id, row.cuts(), valid.cuts());
		this.logos.prefetch(valid.website());
		checkAlerts(id);
		return get(principal, id);
	}

	/** True when the series changed: a cut added or removed, or a new amount, how often or anchor. */
	private static boolean planChanged(List<CutRow> old, List<CutRow> now) {
		if (old.size() != now.size()) {
			return true;
		}
		Map<UUID, CutRow> byId = new HashMap<>();
		old.forEach((c) -> byId.put(c.id(), c));
		for (CutRow c : now) {
			CutRow before = byId.get(c.id());
			if (before == null || before.amount().compareTo(c.amount()) != 0 || !before.unit().equals(c.unit())
					|| before.every() != c.every() || !before.anchor().equals(c.anchor())) {
				return true;
			}
		}
		return false;
	}

	/** Saves the cuts of a balance: updates the kept ones, adds the new ones, removes the others. */
	private void saveCuts(UUID balanceId, List<CutRow> old, List<CutRow> now) {
		Set<UUID> kept = new HashSet<>();
		Set<UUID> oldIds = new HashSet<>();
		old.forEach((c) -> oldIds.add(c.id()));
		for (CutRow c : now) {
			kept.add(c.id());
			if (oldIds.contains(c.id())) {
				this.jdbc.update("UPDATE balance_cuts SET position = ?, label = ?, amount = ?, repeat_unit = ?, "
						+ "repeat_every = ?, anchor_date = ? WHERE id = ?", c.position(), c.label(), c.amount(), c.unit(),
						c.every(), Date.valueOf(c.anchor()), c.id());
			}
			else {
				this.jdbc.update("INSERT INTO balance_cuts (id, balance_id, position, label, amount, repeat_unit, "
						+ "repeat_every, anchor_date) VALUES (?, ?, ?, ?, ?, ?, ?, ?)", c.id(), balanceId, c.position(),
						c.label(), c.amount(), c.unit(), c.every(), Date.valueOf(c.anchor()));
			}
		}
		for (CutRow c : old) {
			if (!kept.contains(c.id())) {
				this.jdbc.update("DELETE FROM balance_cuts WHERE id = ?", c.id());
			}
		}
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
		event(id, "DELETED", today, null, row.schedule().guess(row.startAmount(), row.startDate(), today), null, null,
				actor.getId());
	}

	// ---- the trash (OWNER) ----

	/** The trash (OWNER), last trashed first. @throws ApiException 403 {@code forbidden} */
	@Transactional(readOnly = true)
	public List<Balance> trashList(AuthUser principal) {
		User owner = this.actors.owner(principal);
		List<Row> rows = withCuts(this.jdbc.query(
				"SELECT " + COLUMNS + " FROM balances WHERE deleted_at IS NOT NULL ORDER BY deleted_at DESC, id",
				BalanceService::map));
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
			event(id, "RESTORED", today, null, row.schedule().guess(row.startAmount(), row.startDate(), today), null,
					null, owner.getId());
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
		BigDecimal before = row.schedule().guess(row.startAmount(), row.startDate(), date);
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
		BigDecimal before = row.schedule().guess(row.startAmount(), row.startDate(), today);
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
	 * low limit) and BALANCE_SOON (a reminder). None for a balance in the trash.
	 * <p>
	 * Reminders: only the smallest remind day d with daysLeft ≤ d is sent (found at 2 days
	 * left with [7, 3, 1]: the "3" one only). Each once per start point and empty date (a new
	 * empty date arms them again). A bigger day that was skipped is never sent later, as
	 * daysLeft only goes down.
	 * @return how many alerts were added (all people)
	 */
	int checkAlerts(UUID id) {
		Row row = withCuts(this.jdbc.query("SELECT " + COLUMNS + " FROM balances WHERE id = ? AND deleted_at IS NULL",
				BalanceService::map, id))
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
		Integer remind = (state.daysLeft() != null) ? reminder(row.remindDays(), state.daysLeft()) : null;
		if (remind != null) {
			LocalDate empty = state.emptyDate();
			String title;
			String body;
			if (state.daysLeft() <= 1) {
				BigDecimal lastCut = row.schedule().taken(empty.minusDays(1), empty).setScale(2);
				title = row.name() + " runs out tomorrow";
				body = "The $" + Totals.money(lastCut) + " cut on " + DAY.format(empty)
						+ " can fail. Top it up today.";
			}
			else {
				title = row.name() + " runs out in " + state.daysLeft() + " days";
				body = "Around " + DAY.format(empty) + ". Guessed balance: $" + Totals.money(state.guess())
						+ ". Time to top it up.";
			}
			added += this.alerts.addForCompany(BALANCE_SOON, title, body, link,
					key + "soon-" + empty + "-" + remind);
		}
		return added;
	}

	/** The smallest remind day that is at least daysLeft; null = none applies. */
	static Integer reminder(List<Integer> remindDays, long daysLeft) {
		Integer pick = null;
		for (int d : remindDays) {
			if (d >= daysLeft && (pick == null || d < pick)) {
				pick = d;
			}
		}
		return pick;
	}

	private static String alertPrefix(UUID id, int startSeq) {
		return "balance:" + id + ":" + startSeq + ":";
	}

	// ---- helpers ----

	LocalDate today() {
		return LocalDate.now(this.clock.withZone(ZONE));
	}

	static State state(Row row, LocalDate today) {
		BalanceSchedule schedule = row.schedule();
		BigDecimal guess = schedule.guess(row.startAmount(), row.startDate(), today);
		LocalDate empty = schedule.emptyDate(row.startAmount(), row.startDate());
		LocalDate low = (row.lowLimit() != null)
				? schedule.belowLimitDate(row.startAmount(), row.startDate(), row.lowLimit()) : null;
		Long daysLeft = (empty != null) ? ChronoUnit.DAYS.between(today, empty) : null;
		int percent = (row.startAmount().signum() > 0) ? guess.multiply(BigDecimal.valueOf(100))
			.divide(row.startAmount(), 0, java.math.RoundingMode.HALF_UP)
			.intValue() : 0;
		BigDecimal nextCutAmount = schedule.nextCutAmount(today);
		return new State(guess, empty, low, daysLeft, schedule.nextCutAfter(today), nextCutAmount,
				schedule.perMonth(), percent,
				BalanceMath.urgency(guess, nextCutAmount, row.lowLimit(), empty,
						row.remindDays().isEmpty() ? 0 : row.remindDays().get(0), today));
	}

	private Valid check(BalanceRequest request, Row existing, LocalDate today) {
		List<CutRow> cuts = checkCuts(request.cuts(), (existing != null) ? existing.cuts() : List.of(), today);
		Category category = this.categories.findById(request.categoryId())
			.orElseThrow(() -> invalid("categoryId: unknown category"));
		boolean keepsOld = existing != null && existing.categoryId().equals(category.getId());
		if (!keepsOld && !this.categoryService.isPickable(category)) {
			throw invalid("categoryId: this category (or its parent) is archived");
		}
		CategoryKinds.checkFits(category.getKind(), "EXPENSE");
		BigDecimal lowLimit = (request.lowLimit() != null && !request.lowLimit().isBlank())
				? moneyOrZero("lowLimit", request.lowLimit()) : null;
		BigDecimal biggest = cuts.stream().map(CutRow::amount).max(BigDecimal::compareTo).orElseThrow();
		if (lowLimit != null && lowLimit.compareTo(biggest) < 0) {
			throw invalid("lowLimit: must be at least the biggest cut");
		}
		List<Integer> remindDays = checkRemindDays(request.remindDays());
		String note = (request.note() != null && !request.note().isBlank()) ? request.note().strip() : null;
		return new Valid(cuts, Websites.normalize(request.website()), lowLimit, remindDays, note);
	}

	/**
	 * The reminders, biggest first: 0 to 5 days, each 1 to 365, no duplicates. Null = the
	 * default [7, 3, 1]; [] = no reminders.
	 */
	static List<Integer> checkRemindDays(List<Integer> days) {
		if (days == null) {
			return DEFAULT_REMIND_DAYS;
		}
		if (days.size() > MAX_REMINDERS) {
			throw invalid("remindDays: up to " + MAX_REMINDERS + " days");
		}
		Set<Integer> seen = new HashSet<>();
		for (Integer d : days) {
			if (d == null || d < 1 || d > 365) {
				throw invalid("remindDays: each must be 1 to 365");
			}
			if (!seen.add(d)) {
				throw invalid("remindDays: no duplicates");
			}
		}
		return biggestFirst(days);
	}

	private static List<Integer> biggestFirst(List<Integer> days) {
		List<Integer> sorted = new ArrayList<>(days);
		sorted.sort(Comparator.reverseOrder());
		return List.copyOf(sorted);
	}

	/** A Postgres int[] literal, like {7,3,1}. */
	private static String pgArray(List<Integer> days) {
		return "{" + String.join(",", days.stream().map(String::valueOf).toList()) + "}";
	}

	private static List<Integer> remindDays(ResultSet rs) throws SQLException {
		java.sql.Array array = rs.getArray("remind_days");
		if (array == null) {
			return List.of();
		}
		List<Integer> days = new ArrayList<>();
		for (Object d : (Object[]) array.getArray()) {
			days.add(((Number) d).intValue());
		}
		return biggestFirst(days);
	}

	/**
	 * The cuts sent, checked, in the order sent. An id must be one of this balance's cuts
	 * (edit), once; no id = a new cut.
	 */
	private static List<CutRow> checkCuts(List<CutRequest> requests, List<CutRow> existing, LocalDate today) {
		if (requests == null || requests.isEmpty() || requests.size() > MAX_CUTS) {
			throw invalid("cuts: must have 1 to " + MAX_CUTS + " cuts");
		}
		Map<UUID, CutRow> byId = new HashMap<>();
		existing.forEach((c) -> byId.put(c.id(), c));
		Set<UUID> seen = new HashSet<>();
		List<CutRow> cuts = new ArrayList<>();
		for (int i = 0; i < requests.size(); i++) {
			CutRequest request = requests.get(i);
			String field = "cuts[" + i + "].";
			if (request == null) {
				throw invalid("cuts[" + i + "]: must not be null");
			}
			CutRow old = null;
			if (request.id() != null) {
				old = byId.get(request.id());
				if (old == null) {
					throw invalid(field + "id: not a cut of this balance");
				}
				if (!seen.add(request.id())) {
					throw invalid(field + "id: sent twice");
				}
			}
			BigDecimal amount = Money.parse(field + "amount", request.amount());
			if (BalanceMath.TIMES_A_MONTH.equals(request.unit())) {
				if (request.every() < 1 || request.every() > 31) {
					throw invalid(field + "every: TIMES_A_MONTH must be 1 to 31");
				}
			}
			else if (request.every() < 1 || request.every() > Recurrence.maxEvery(request.unit())) {
				throw invalid(field + "every: for " + request.unit() + " must be 1 to "
						+ Recurrence.maxEvery(request.unit()));
			}
			if (request.label() != null && request.label().length() > LABEL_MAX) {
				throw invalid(field + "label: must be at most " + LABEL_MAX + " characters");
			}
			LocalDate anchor = anchor(request, old, today, field);
			cuts.add(new CutRow((old != null) ? old.id() : UUID.randomUUID(), i, request.label(), amount,
					request.unit(), request.every(), anchor));
		}
		return cuts;
	}

	/**
	 * The first cut date of a cut's series. Empty = keep the series (edit, same cut and how
	 * often) or one step after today. When the date sent is the next cut the series already
	 * has, the series is kept (no drift).
	 */
	private static LocalDate anchor(CutRequest request, CutRow existing, LocalDate today, String field) {
		boolean sameRepeat = existing != null && existing.unit().equals(request.unit())
				&& existing.every() == request.every();
		if (request.nextCut() == null || request.nextCut().isBlank()) {
			return sameRepeat ? existing.anchor() : BalanceMath.oneStepAfter(request.unit(), request.every(), today);
		}
		LocalDate next;
		try {
			next = Recurrence.parseDate(request.nextCut());
		}
		catch (ApiException ex) {
			throw invalid(field + "nextCut: must be a real date like 2026-03-31");
		}
		if (sameRepeat && (next.equals(existing.anchor()) || next.equals(existing.math().nextCutAfter(today)))) {
			return existing.anchor();
		}
		if (!next.isAfter(today)) {
			throw invalid(field + "nextCut: must be after today");
		}
		if (next.isAfter(today.plusYears(5))) {
			throw invalid(field + "nextCut: must be within 5 years");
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
		return withCuts(this.jdbc.query(
				"SELECT " + COLUMNS + " FROM balances WHERE id = ?" + (lock ? " FOR UPDATE" : ""), BalanceService::map,
				id))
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
				rs.getObject("category_id", UUID.class), rs.getBigDecimal("low_limit"), remindDays(rs),
				rs.getString("note"), rs.getBigDecimal("start_amount"), rs.getDate("start_date").toLocalDate(),
				rs.getInt("start_seq"), rs.getObject("created_by", UUID.class), rs.getTimestamp("created_at").toInstant(),
				rs.getObject("updated_by", UUID.class), rs.getTimestamp("updated_at").toInstant(),
				(rs.getTimestamp("deleted_at") != null) ? rs.getTimestamp("deleted_at").toInstant() : null,
				rs.getObject("deleted_by", UUID.class), List.of());
	}

	private static CutRow mapCut(ResultSet rs) throws SQLException {
		return new CutRow(rs.getObject("id", UUID.class), rs.getInt("position"), rs.getString("label"),
				rs.getBigDecimal("amount"), rs.getString("repeat_unit"), rs.getInt("repeat_every"),
				rs.getDate("anchor_date").toLocalDate());
	}

	/** The rows with their cuts (in their order), loaded at once. */
	private List<Row> withCuts(List<Row> rows) {
		if (rows.isEmpty()) {
			return rows;
		}
		Map<UUID, List<CutRow>> byBalance = new HashMap<>();
		Object[] ids = rows.stream().map(Row::id).toArray();
		this.jdbc.query("SELECT " + CUT_COLUMNS + " FROM balance_cuts WHERE balance_id IN ("
				+ String.join(", ", Collections.nCopies(ids.length, "?")) + ") ORDER BY position, id", (rs) -> {
					byBalance.computeIfAbsent(rs.getObject("balance_id", UUID.class), (k) -> new ArrayList<>())
						.add(mapCut(rs));
				}, ids);
		return rows.stream().map((row) -> row.withCuts(byBalance.getOrDefault(row.id(), List.of()))).toList();
	}

	private static final Map<String, Integer> URGENCY_ORDER = Map.of("RED", 0, "AMBER", 1, "GREEN", 2);

	/** RED, then AMBER, then GREEN; then the soonest empty date; then the name. */
	static final Comparator<Balance> URGENT_FIRST = Comparator
		.comparing((Balance b) -> URGENCY_ORDER.getOrDefault(b.urgency(), 3))
		.thenComparing(Balance::emptyDate, Comparator.nullsLast(Comparator.naturalOrder()))
		.thenComparing(Balance::name, String.CASE_INSENSITIVE_ORDER);

	record Row(UUID id, String name, String website, UUID categoryId, BigDecimal lowLimit, List<Integer> remindDays,
			String note, BigDecimal startAmount, LocalDate startDate, int startSeq, UUID createdBy, Instant createdAt,
			UUID updatedBy, Instant updatedAt, Instant deletedAt, UUID deletedBy, List<CutRow> cuts) {

		Row withCuts(List<CutRow> list) {
			return new Row(this.id, this.name, this.website, this.categoryId, this.lowLimit, this.remindDays, this.note,
					this.startAmount, this.startDate, this.startSeq, this.createdBy, this.createdAt, this.updatedBy,
					this.updatedAt, this.deletedAt, this.deletedBy, List.copyOf(list));
		}

		BalanceSchedule schedule() {
			return new BalanceSchedule(
					this.cuts.stream().map((c) -> new BalanceSchedule.Cut(c.math(), c.amount())).toList());
		}

	}

	/** One cut of a balance (a row of balance_cuts). */
	record CutRow(UUID id, int position, String label, BigDecimal amount, String unit, int every, LocalDate anchor) {

		BalanceMath math() {
			return new BalanceMath(this.unit, this.every, this.anchor);
		}

	}

	record State(BigDecimal guess, LocalDate emptyDate, LocalDate belowLimitDate, Long daysLeft, LocalDate nextCut,
			BigDecimal nextCutAmount, BigDecimal perMonth, int percent, String urgency) {
	}

	private record EventRow(String kind, LocalDate date, BigDecimal amount, BigDecimal guessBefore,
			BigDecimal startAfter, UUID transactionId, UUID userId) {
	}

	private record Valid(List<CutRow> cuts, String website, BigDecimal lowLimit, List<Integer> remindDays,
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

		/** The cuts, soonest next cut first (same day: the order they were typed in). */
		List<Cut> cuts(Row row) {
			List<Cut> cuts = new ArrayList<>();
			List<CutRow> sorted = new ArrayList<>(row.cuts());
			sorted.sort(Comparator.comparing((CutRow c) -> c.math().nextCutAfter(this.today))
				.thenComparingInt(CutRow::position));
			for (CutRow c : sorted) {
				cuts.add(new Cut(c.id(), c.label(), Totals.money(c.amount()), c.unit(), c.every(),
						c.math().nextCutAfter(this.today)));
			}
			return cuts;
		}

		Balance balance(Row row) {
			State s = state(row, this.today);
			return new Balance(row.id(), row.name(), row.website(), logoUrls(row), category(row), cuts(row), s.nextCut(),
					Totals.money(s.nextCutAmount()), Totals.money(row.schedule().biggest()),
					(row.lowLimit() != null) ? Totals.money(row.lowLimit()) : null, row.remindDays(), row.note(),
					Totals.money(row.startAmount()), row.startDate(), Totals.money(s.guess()), s.percent(),
					Totals.money(s.perMonth()), s.emptyDate(), s.daysLeft(), s.guess().signum() <= 0,
					s.belowLimitDate(), s.urgency(), user(row.createdBy()), row.createdAt(), user(row.updatedBy()),
					row.updatedAt(), this.canEdit, row.deletedAt(), user(row.deletedBy()));
		}

	}

}
