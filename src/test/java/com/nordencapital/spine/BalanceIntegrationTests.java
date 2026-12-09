package com.nordencapital.spine;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.nordencapital.spine.IntegrationTestBase.Client;
import com.nordencapital.spine.alert.AlertService;
import com.nordencapital.spine.balance.BalanceService;
import com.nordencapital.spine.user.Role;
import com.nordencapital.spine.user.User;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Balances: everyone in the company adds, edits, recharges and fixes; the guess from the
 * start point, recharge (one expense, proof required), fix, alerts to everyone (once per
 * start point) and the alert scope.
 */
class BalanceIntegrationTests extends IntegrationTestBase {

	private static final LocalDate TODAY = LocalDate.now(ZoneId.of("Africa/Casablanca"));

	@Autowired
	private BalanceService job;

	@Autowired
	private AlertService alertService;

	@Test
	void everyoneAddsEditsRechargesAndFixes() {
		activeUser("boss@example.com", Role.OWNER);
		activeUser("emp@example.com", Role.MEMBER);
		Client b = loggedIn("boss@example.com");
		Client e = loggedIn("emp@example.com");

		// A member adds one (the admin path stays OWNER only).
		assertThat(e.post("/api/admin/balances", body(e, "Twilio", "DAY", 1, null))).hasStatus(HttpStatus.FORBIDDEN);
		MvcTestResult created = e.post("/api/balances", body(e, "Twilio", "DAY", 1, null));
		assertThat(created).hasStatus(HttpStatus.CREATED);
		assertThat(created).bodyJson().extractingPath("$.balance.name").isEqualTo("Twilio");
		assertThat(created).bodyJson().extractingPath("$.balance.website").isEqualTo("twilio.com");
		// The logo may come from the real site (it can change), so only check where it is from.
		assertThat(created).bodyJson().extractingPath("$.balance.logoUrls[0]").asString()
			.matches("https://(www[.])?twilio[.]com/.+");
		assertThat(created).bodyJson().extractingPath("$.balance.guess").isEqualTo("80.00");
		assertThat(created).bodyJson().extractingPath("$.balance.percent").isEqualTo(100);
		assertThat(created).bodyJson().extractingPath("$.balance.perMonth").isEqualTo("194.82");
		assertThat(created).bodyJson().extractingPath("$.balance.nextCut").isEqualTo(TODAY.plusDays(1).toString());
		// 80 / 6.40 = 12.5: empty on the 13th cut.
		assertThat(created).bodyJson().extractingPath("$.balance.emptyDate").isEqualTo(TODAY.plusDays(13).toString());
		assertThat(created).bodyJson().extractingPath("$.balance.daysLeft").isEqualTo(13);
		assertThat(created).bodyJson().extractingPath("$.balance.lowFrom").isEqualTo(TODAY.plusDays(9).toString());
		assertThat(created).bodyJson().extractingPath("$.balance.urgency").isEqualTo("GREEN");
		assertThat(created).bodyJson().extractingPath("$.balance.canEdit").isEqualTo(true);
		assertThat(created).bodyJson().extractingPath("$.balance.deletedAt").isNull();
		assertThat(created).bodyJson().extractingPath("$.history[0].type").isEqualTo("CREATED");
		assertThat(created).bodyJson().extractingPath("$.history[0].amount").isEqualTo("80.00");
		assertThat(created).bodyJson().extractingPath("$.history[0].by.name").isNotNull();
		String id = id();

		// Everyone reads, with canEdit true.
		for (Client c : List.of(b, e)) {
			assertThat(c.get("/api/balances")).bodyJson().extractingPath("$.items[0].canEdit").isEqualTo(true);
			assertThat(c.get("/api/balances/" + id)).bodyJson().extractingPath("$.balance.name").isEqualTo("Twilio");
		}

		// A member edits: 8 times a month.
		MvcTestResult edited = e.put("/api/balances/" + id, body(e, "Twilio SMS", "TIMES_A_MONTH", 8, null));
		assertThat(edited).hasStatusOk();
		assertThat(edited).bodyJson().extractingPath("$.balance.name").isEqualTo("Twilio SMS");
		assertThat(edited).bodyJson().extractingPath("$.balance.perMonth").isEqualTo("51.20");
		assertThat(edited).bodyJson().extractingPath("$.balance.startAmount").isEqualTo("80.00");

		// A member recharges (one company expense by the member, proof required) and fixes.
		String file = FilesIntegrationTests.uploadedId(e.upload("r.pdf", "application/pdf", TestFiles.PDF));
		assertThat(e.post("/api/balances/" + id + "/recharge",
				"{\"amount\":\"10\",\"date\":\"" + TODAY + "\",\"fileIds\":[]}"))
			.hasStatus(HttpStatus.BAD_REQUEST);
		MvcTestResult recharged = e.post("/api/balances/" + id + "/recharge", recharge("10", TODAY, file, null));
		assertThat(recharged).hasStatusOk();
		assertThat(recharged).bodyJson().extractingPath("$.history[0].type").isEqualTo("RECHARGE");
		assertThat(recharged).bodyJson().extractingPath("$.balance.startAmount").isEqualTo("90.00");
		assertThat(this.jdbc.queryForObject("SELECT count(*) FROM transactions t JOIN users u ON u.id = t.created_by "
				+ "WHERE u.email = 'emp@example.com' AND t.description = 'Twilio SMS recharge'", Integer.class))
			.isEqualTo(1);
		MvcTestResult fixed = e.post("/api/balances/" + id + "/fix", "{\"amount\":\"5\"}");
		assertThat(fixed).hasStatusOk();
		assertThat(fixed).bodyJson().extractingPath("$.balance.guess").isEqualTo("5.00");
		assertThat(fixed).bodyJson().extractingPath("$.history[0].type").isEqualTo("FIX");

		// The owner still uses the admin paths (aliases).
		assertThat(b.post("/api/admin/balances/" + id + "/fix", "{\"amount\":\"6\"}")).hasStatusOk();
		assertThat(b.put("/api/admin/balances/" + id, body(b, "Twilio SMS", "TIMES_A_MONTH", 8, null))).hasStatusOk();

		// Bad input.
		assertThat(e.post("/api/balances", body(e, "Bad", "TIMES_A_MONTH", 40, null))).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(e.post("/api/balances", body(e, "Bad", "DAY", 1, TODAY.toString()))).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(e.post("/api/balances", body(e, "Bad", "DAY", 1, null).replace("\"80\"", "\"-1\"")))
			.hasStatus(HttpStatus.BAD_REQUEST);
		// The first top-up must be more than 0.
		MvcTestResult zero = e.post("/api/balances", body(e, "Bad", "DAY", 1, null).replace("\"80\"", "\"0\""));
		assertThat(zero).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(zero).bodyJson().extractingPath("$.error").isEqualTo("validation_error");

		// A member deletes: it goes to the trash (see BalanceTrashIntegrationTests).
		assertThat(e.delete("/api/balances/" + id)).hasStatus(HttpStatus.NO_CONTENT);
		assertThat(e.get("/api/balances/" + id)).hasStatus(HttpStatus.NOT_FOUND);
		assertThat(count("balances")).isEqualTo(1);
	}

	@Test
	void lowLimitIsOptionalButAtLeastTheCut() {
		activeUser("emp@example.com", Role.MEMBER);
		Client e = loggedIn("emp@example.com");
		// Cut 6.40: below → 400, equal → OK, empty → OK.
		MvcTestResult belowCut = e.post("/api/balances",
				body(e, "Low", "DAY", 1, null).replace("\"lowLimit\":\"25\"", "\"lowLimit\":\"6.39\""));
		assertThat(belowCut).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(belowCut).bodyJson().extractingPath("$.error").isEqualTo("validation_error");
		assertThat(belowCut).bodyJson().extractingPath("$.message").isEqualTo("lowLimit: must be at least the biggest cut");
		MvcTestResult equalCut = e.post("/api/balances",
				body(e, "Equal", "DAY", 1, null).replace("\"lowLimit\":\"25\"", "\"lowLimit\":\"6.40\""));
		assertThat(equalCut).hasStatus(HttpStatus.CREATED);
		assertThat(equalCut).bodyJson().extractingPath("$.balance.lowLimit").isEqualTo("6.40");
		MvcTestResult noLimit = e.post("/api/balances",
				body(e, "NoLimit", "DAY", 1, null).replace("\"lowLimit\":\"25\"", "\"lowLimit\":\"\""));
		assertThat(noLimit).hasStatus(HttpStatus.CREATED);
		assertThat(noLimit).bodyJson().extractingPath("$.balance.lowLimit").isNull();
		String id = id("NoLimit");

		// Edit checks it too.
		MvcTestResult editBelow = e.put("/api/balances/" + id,
				body(e, "NoLimit", "DAY", 1, null).replace("\"lowLimit\":\"25\"", "\"lowLimit\":\"5\""));
		assertThat(editBelow).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(editBelow).bodyJson().extractingPath("$.error").isEqualTo("validation_error");
		assertThat(count("balances")).isEqualTo(2);
	}

	@Test
	void guessFromAPastStartAndUrgentFirst() {
		activeUser("boss@example.com", Role.OWNER);
		Client b = loggedIn("boss@example.com");
		b.post("/api/admin/balances", body(b, "Green", "DAY", 1, null));
		b.post("/api/admin/balances", body(b, "Amber", "DAY", 1, null));
		b.post("/api/admin/balances", body(b, "Red", "DAY", 1, null));
		// Started 6 days ago, first cut 5 days ago: 6 cuts (today included).
		startedAgo("Amber", 6, "80.00");
		startedAgo("Red", 20, "80.00");

		MvcTestResult list = b.get("/api/balances");
		assertThat(list).bodyJson().extractingPath("$.items[*].name").isEqualTo(List.of("Red", "Amber", "Green"));
		assertThat(list).bodyJson().extractingPath("$.items[0].guess").isEqualTo("0.00");
		assertThat(list).bodyJson().extractingPath("$.items[0].empty").isEqualTo(true);
		assertThat(list).bodyJson().extractingPath("$.items[0].urgency").isEqualTo("RED");
		assertThat(list).bodyJson().extractingPath("$.items[1].guess").isEqualTo("41.60");
		assertThat(list).bodyJson().extractingPath("$.items[1].percent").isEqualTo(52);
		assertThat(list).bodyJson().extractingPath("$.items[1].daysLeft").isEqualTo(7);
		assertThat(list).bodyJson().extractingPath("$.items[1].urgency").isEqualTo("AMBER");
		assertThat(list).bodyJson().extractingPath("$.items[2].urgency").isEqualTo("GREEN");
		assertThat(list).bodyJson().extractingPath("$.summary.count").isEqualTo(3);
		assertThat(list).bodyJson().extractingPath("$.summary.needRecharge").isEqualTo(2);
		assertThat(list).bodyJson().extractingPath("$.summary.perMonth").isEqualTo("584.46");

		// The detail groups the guessed cuts after the event.
		MvcTestResult detail = b.get("/api/balances/" + id("Amber"));
		assertThat(detail).bodyJson().extractingPath("$.history[0].type").isEqualTo("CUTS");
		assertThat(detail).bodyJson().extractingPath("$.history[0].count").isEqualTo(6);
		assertThat(detail).bodyJson().extractingPath("$.history[0].from").isEqualTo(TODAY.minusDays(5).toString());
		assertThat(detail).bodyJson().extractingPath("$.history[0].to").isEqualTo(TODAY.toString());
		assertThat(detail).bodyJson().extractingPath("$.history[0].total").isEqualTo("38.40");
		assertThat(detail).bodyJson().extractingPath("$.history[1].type").isEqualTo("CREATED");
	}

	@Test
	void createNeedsAProofAndAddsTheFirstTopUpExpense() {
		activeUser("boss@example.com", Role.OWNER);
		Client b = loggedIn("boss@example.com");

		// No proof (empty or missing): 400, nothing saved.
		MvcTestResult empty = b.post("/api/balances",
				bodyNoProof("Twilio", "DAY", 1, null).replace("}", ",\"fileIds\":[]}"));
		assertThat(empty).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(empty).bodyJson().extractingPath("$.error").isEqualTo("proof_required");
		MvcTestResult missing = b.post("/api/balances", bodyNoProof("Twilio", "DAY", 1, null));
		assertThat(missing).bodyJson().extractingPath("$.error").isEqualTo("proof_required");
		assertThat(count("balances") + count("balance_events") + count("transactions")).isZero();

		// A date in the future: 400, nothing saved.
		MvcTestResult future = b.post("/api/balances", body(b, "Twilio", "DAY", 1, null).replace("}",
				",\"date\":\"" + TODAY.plusDays(1) + "\"}"));
		assertThat(future).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(future).bodyJson().extractingPath("$.error").isEqualTo("future_date");
		assertThat(count("balances") + count("balance_events") + count("transactions")).isZero();

		// Good: one company expense "<name> recharge" with the proof, on the top-up date; the
		// start point is that date and CREATED links to the expense.
		String file = proof(b);
		LocalDate date = TODAY.minusDays(2);
		MvcTestResult created = b.post("/api/balances", bodyNoProof("Twilio", "DAY", 1, null).replace("}",
				",\"fileIds\":[\"" + file + "\"],\"date\":\"" + date + "\"}"));
		assertThat(created).hasStatus(HttpStatus.CREATED);
		assertThat(created).bodyJson().extractingPath("$.balance.startAmount").isEqualTo("80.00");
		assertThat(created).bodyJson().extractingPath("$.balance.startDate").isEqualTo(date.toString());
		assertThat(count("transactions")).isEqualTo(1);
		var tx = this.jdbc.queryForMap("SELECT id, type, amount, date, description, website, category_id FROM transactions");
		assertThat(tx.get("type")).isEqualTo("EXPENSE");
		assertThat(tx.get("amount").toString()).isEqualTo("80.00");
		assertThat(tx.get("date").toString()).isEqualTo(date.toString());
		assertThat(tx.get("description")).isEqualTo("Twilio recharge");
		assertThat(tx.get("website")).isEqualTo("twilio.com");
		assertThat(tx.get("category_id").toString()).isEqualTo(food());
		assertThat(this.jdbc.queryForObject("SELECT count(*) FROM files WHERE transaction_id = ? AND id = ?::uuid",
				Integer.class, tx.get("id"), file)).isEqualTo(1);
		assertThat(this.jdbc.queryForObject("SELECT transaction_id FROM balance_events WHERE kind = 'CREATED'",
				java.util.UUID.class)).isEqualTo(tx.get("id"));
		assertThat(created).bodyJson().extractingPath("$.history[-1:].type").isEqualTo(List.of("CREATED"));
		assertThat(created).bodyJson().extractingPath("$.history[-1:].transactionId")
			.isEqualTo(List.of(tx.get("id").toString()));

		// Edit ignores fileIds and date: no new expense.
		assertThat(b.put("/api/balances/" + id(), body(b, "Twilio", "DAY", 1, null))).hasStatusOk();
		assertThat(count("transactions")).isEqualTo(1);
	}

	@Test
	void rechargeNeedsAProofAndAddsOneExpense() throws Exception {
		activeUser("boss@example.com", Role.OWNER);
		Client b = loggedIn("boss@example.com");
		b.post("/api/admin/balances", body(b, "Twilio", "DAY", 1, null));
		String id = id();
		startedAgo("Twilio", 6, "80.00");

		// No proof: 400, nothing saved.
		MvcTestResult noProof = b.post("/api/admin/balances/" + id + "/recharge",
				"{\"amount\":\"50\",\"date\":\"" + TODAY + "\",\"fileIds\":[]}");
		assertThat(noProof).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(noProof).bodyJson().extractingPath("$.error").isEqualTo("proof_required");
		// Only the expense of the first top-up (create).
		assertThat(count("transactions")).isEqualTo(1);
		assertThat(count("balance_events")).isEqualTo(1);

		String file = FilesIntegrationTests.uploadedId(b.upload("r.pdf", "application/pdf", TestFiles.PDF));
		// Before the start point: 400.
		assertThat(b.post("/api/admin/balances/" + id + "/recharge", recharge("50", TODAY.minusDays(7), file, null)))
			.hasStatus(HttpStatus.BAD_REQUEST);

		MvcTestResult done = b.post("/api/admin/balances/" + id + "/recharge", recharge("50", TODAY, file, "Card 4242"));
		assertThat(done).hasStatusOk();
		// New start = guess 41.60 + 50.
		assertThat(done).bodyJson().extractingPath("$.balance.startAmount").isEqualTo("91.60");
		assertThat(done).bodyJson().extractingPath("$.balance.guess").isEqualTo("91.60");
		assertThat(done).bodyJson().extractingPath("$.history[0].type").isEqualTo("RECHARGE");
		assertThat(done).bodyJson().extractingPath("$.history[0].guessBefore").isEqualTo("41.60");
		assertThat(done).bodyJson().extractingPath("$.history[0].by.name").isNotNull();

		// One more company expense: amount, date, category and website of the balance, the proof.
		assertThat(count("transactions")).isEqualTo(2);
		var tx = this.jdbc.queryForMap(
				"SELECT id, type, amount, date, description, website, category_id FROM transactions WHERE amount = 50");
		assertThat(tx.get("type")).isEqualTo("EXPENSE");
		assertThat(tx.get("amount").toString()).isEqualTo("50.00");
		assertThat(tx.get("date").toString()).isEqualTo(TODAY.toString());
		assertThat(tx.get("description")).isEqualTo("Twilio recharge");
		assertThat(tx.get("website")).isEqualTo("twilio.com");
		assertThat(tx.get("category_id").toString()).isEqualTo(food());
		assertThat(done).bodyJson().extractingPath("$.history[0].transactionId").isEqualTo(tx.get("id").toString());
		assertThat(this.jdbc.queryForObject("SELECT count(*) FROM files WHERE transaction_id = ?", Integer.class,
				tx.get("id"))).isEqualTo(1);
		assertThat(this.jdbc.queryForObject("SELECT text FROM transaction_comments", String.class))
			.isEqualTo("Card 4242");

		// Fix: new start, no expense.
		MvcTestResult fixed = b.post("/api/admin/balances/" + id + "/fix", "{\"amount\":\"30\"}");
		assertThat(fixed).hasStatusOk();
		assertThat(fixed).bodyJson().extractingPath("$.balance.guess").isEqualTo("30.00");
		assertThat(fixed).bodyJson().extractingPath("$.history[0].type").isEqualTo("FIX");
		assertThat(fixed).bodyJson().extractingPath("$.history[0].guessBefore").isEqualTo("91.60");
		assertThat(count("transactions")).isEqualTo(2);
		assertThat(b.post("/api/admin/balances/" + id + "/fix", "{\"amount\":\"0\"}")).hasStatusOk();
		assertThat(b.post("/api/admin/balances/" + id + "/fix", "{\"amount\":\"-3\"}")).hasStatus(HttpStatus.BAD_REQUEST);
	}

	@Test
	void alertsGoToEveryoneOncePerStartPoint() {
		User boss = activeUser("boss@example.com", Role.OWNER);
		User emp = activeUser("emp@example.com", Role.MEMBER);
		User other = activeUser("other@example.com", Role.MEMBER);
		User gone = disabledUser("gone@example.com", Role.MEMBER);
		Client b = loggedIn("boss@example.com");
		Client e = loggedIn("emp@example.com");
		b.post("/api/admin/balances", body(b, "Twilio", "DAY", 1, null));
		String id = id();
		assertThat(count("notifications")).isZero();

		// Runs out in 7 days: BALANCE_SOON for everyone active, once.
		startedAgo("Twilio", 6, "80.00");
		this.job.runAlerts();
		this.job.runAlerts();
		for (User user : List.of(boss, emp, other)) {
			assertThat(alerts(user, BalanceService.BALANCE_SOON)).isEqualTo(1);
		}
		assertThat(alerts(gone, BalanceService.BALANCE_SOON)).isZero();
		assertThat(count("notifications")).isEqualTo(3);
		MvcTestResult mine = e.get("/api/alerts");
		assertThat(mine).bodyJson().extractingPath("$.items[0].scope").isEqualTo("COMPANY");
		assertThat(mine).bodyJson().extractingPath("$.items[0].title").isEqualTo("Twilio runs out in 7 days");
		assertThat(mine).bodyJson().extractingPath("$.items[0].link").isEqualTo("/balances/" + id);

		// Fix to 20 (under the $25 limit, empty in 4 cuts): a new start point, so new alerts;
		// the old ones are read.
		b.post("/api/admin/balances/" + id + "/fix", "{\"amount\":\"20\"}");
		assertThat(alerts(emp, BalanceService.BALANCE_LOW)).isEqualTo(1);
		assertThat(alerts(emp, BalanceService.BALANCE_SOON)).isEqualTo(2);
		assertThat(this.jdbc.queryForObject("SELECT count(*) FROM notifications WHERE read_at IS NULL", Integer.class))
			.isEqualTo(6);
		this.job.runAlerts();
		assertThat(count("notifications")).isEqualTo(9);

		// Fix to 0: BALANCE_EMPTY only.
		b.post("/api/admin/balances/" + id + "/fix", "{\"amount\":\"0\"}");
		assertThat(alerts(other, BalanceService.BALANCE_EMPTY)).isEqualTo(1);
		assertThat(count("notifications")).isEqualTo(12);
		assertThat(e.get("/api/alerts")).bodyJson().extractingPath("$.items[0].title").isEqualTo("Twilio is empty");
	}

	@Test
	void privateAlertsStayPrivate() {
		User boss = activeUser("boss@example.com", Role.OWNER);
		activeUser("emp@example.com", Role.MEMBER);
		Client e = loggedIn("emp@example.com");
		this.jdbc.update("INSERT INTO notifications (id, user_id, scope, kind, title, body, dedupe_key, created_at) "
				+ "VALUES (gen_random_uuid(), ?, 'PRIVATE', 'BUDGET_80', 'Boss budget', 'b', 'k', now())", boss.getId());
		assertThat(e.get("/api/alerts")).bodyJson().extractingPath("$.items.length()").isEqualTo(0);
		Client b = loggedIn("boss@example.com");
		assertThat(b.get("/api/alerts")).bodyJson().extractingPath("$.items[0].scope").isEqualTo("PRIVATE");
		// Only COMPANY or PRIVATE.
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.jdbc.update("UPDATE notifications SET scope = 'X'"))
			.isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
	}

	/** Moves the start point (and the first cut) back in time. */
	@Test
	void alertsSkipInactivePeopleAndReachPeopleWhoJoinLater() {
		User boss = activeUser("boss@example.com", Role.OWNER);
		User emp = activeUser("emp@example.com", Role.MEMBER);
		User gone = disabledUser("gone@example.com", Role.MEMBER);
		User newbie = invitedUser("new@example.com", Role.MEMBER);
		Client b = loggedIn("boss@example.com");

		assertThat(b.post("/api/admin/balances", body(b, "Twilio", "DAY", 1, null))).hasStatus(HttpStatus.CREATED);
		assertThat(b.post("/api/admin/balances/" + id() + "/fix", "{\"amount\":\"0\"}")).hasStatusOk();
		assertThat(alerts(boss, BalanceService.BALANCE_EMPTY)).isEqualTo(1);
		assertThat(alerts(emp, BalanceService.BALANCE_EMPTY)).isEqualTo(1);
		// Disabled and invited people get no alert, not even a private one.
		assertThat(alerts(gone, BalanceService.BALANCE_EMPTY)).isZero();
		assertThat(alerts(newbie, BalanceService.BALANCE_EMPTY)).isZero();
		assertThat(this.alertService.add(gone.getId(), AlertService.BUDGET_80, "t", "b", null, "k")).isFalse();
		assertThat(this.jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ?", Integer.class,
				gone.getId())).isZero();

		// Someone who joins later gets the open company alerts at the next hourly run, once.
		this.jdbc.update("UPDATE users SET status = 'ACTIVE' WHERE id = ?", newbie.getId());
		this.job.runAlerts();
		this.job.runAlerts();
		assertThat(alerts(newbie, BalanceService.BALANCE_EMPTY)).isEqualTo(1);
		assertThat(alerts(boss, BalanceService.BALANCE_EMPTY)).isEqualTo(1);
	}

	@Test
	void severalCutsAreAllTakenAway() throws Exception {
		activeUser("emp@example.com", Role.MEMBER);
		Client e = loggedIn("emp@example.com");
		// Contabo: $33.04, three monthly cuts on different days.
		String cuts = "[{\"label\":\"  Cloud VPS 4 MP + Location \",\"amount\":\"10.90\",\"unit\":\"MONTH\","
				+ "\"every\":1,\"nextCut\":\"" + TODAY.plusDays(10) + "\"},"
				+ "{\"amount\":\"6.60\",\"unit\":\"MONTH\",\"every\":1,\"nextCut\":\"" + TODAY.plusDays(1) + "\"},"
				+ "{\"label\":null,\"amount\":\"8.50\",\"unit\":\"MONTH\",\"every\":1,\"nextCut\":\""
				+ TODAY.plusDays(3) + "\"}]";
		MvcTestResult created = e.post("/api/balances", cutsBody(e, "Contabo", cuts, "10.90", "33.04"));
		assertThat(created).hasStatus(HttpStatus.CREATED);
		// Soonest next cut first; the label is trimmed.
		assertThat(created).bodyJson().extractingPath("$.balance.cuts[*].amount")
			.isEqualTo(List.of("6.60", "8.50", "10.90"));
		assertThat(created).bodyJson().extractingPath("$.balance.cuts[2].label").isEqualTo("Cloud VPS 4 MP + Location");
		assertThat(created).bodyJson().extractingPath("$.balance.cuts[0].label").isNull();
		assertThat(created).bodyJson().extractingPath("$.balance.cuts[0].unit").isEqualTo("MONTH");
		assertThat(created).bodyJson().extractingPath("$.balance.cuts[0].every").isEqualTo(1);
		assertThat(created).bodyJson().extractingPath("$.balance.cuts[0].nextCut").isEqualTo(TODAY.plusDays(1).toString());
		assertThat(created).bodyJson().extractingPath("$.balance.cuts[0].id").isNotNull();
		assertThat(created).bodyJson().extractingPath("$.balance.nextCut").isEqualTo(TODAY.plusDays(1).toString());
		assertThat(created).bodyJson().extractingPath("$.balance.nextCutAmount").isEqualTo("6.60");
		assertThat(created).bodyJson().extractingPath("$.balance.biggestCut").isEqualTo("10.90");
		assertThat(created).bodyJson().extractingPath("$.balance.perMonth").isEqualTo("26.00");
		// 33.04 → 26.44 → 17.94 → 7.04 (under 10.90) → 0.44 → 0 on the 8.50 cut next month.
		assertThat(created).bodyJson().extractingPath("$.balance.lowFrom").isEqualTo(TODAY.plusDays(10).toString());
		assertThat(created).bodyJson().extractingPath("$.balance.emptyDate")
			.isEqualTo(TODAY.plusDays(3).plusMonths(1).toString());
		assertThat(this.jdbc.queryForObject("SELECT count(*) FROM balance_cuts", Integer.class)).isEqualTo(3);

		// The guess after each cut date: move the start and the cuts back in time.
		String id = id("Contabo");
		assertThat(guessAfterMovingBack(e, id, 1)).isEqualTo("26.44");
		assertThat(guessAfterMovingBack(e, id, 2)).isEqualTo("17.94");
		assertThat(guessAfterMovingBack(e, id, 6)).isEqualTo("17.94");
		assertThat(guessAfterMovingBack(e, id, 1)).isEqualTo("7.04");
		MvcTestResult detail = e.get("/api/balances/" + id);
		assertThat(detail).bodyJson().extractingPath("$.balance.urgency").isEqualTo("RED");
		// One CUTS line per cut (newest first), with its label and id.
		assertThat(detail).bodyJson().extractingPath("$.history[*].type")
			.isEqualTo(List.of("CUTS", "CUTS", "CUTS", "CREATED"));
		assertThat(detail).bodyJson().extractingPath("$.history[*].each")
			.isEqualTo(java.util.Arrays.asList("10.90", "8.50", "6.60", null));
		assertThat(detail).bodyJson().extractingPath("$.history[0].label").isEqualTo("Cloud VPS 4 MP + Location");
		assertThat(detail).bodyJson().extractingPath("$.history[0].cutId").isNotNull();
		assertThat(detail).bodyJson().extractingPath("$.history[0].to").isEqualTo(TODAY.toString());
		assertThat(detail).bodyJson().extractingPath("$.history[0].total").isEqualTo("10.90");
		assertThat(detail).bodyJson().extractingPath("$.history[1].label").isNull();
		assertThat(detail).bodyJson().extractingPath("$.history[3].label").isNull();
		assertThat(detail).bodyJson().extractingPath("$.history[3].cutId").isNull();
	}

	@Test
	void lowLimitIsAtLeastTheBiggestCut() {
		activeUser("emp@example.com", Role.MEMBER);
		Client e = loggedIn("emp@example.com");
		String cuts = "[{\"amount\":\"6.40\",\"unit\":\"DAY\",\"every\":1},"
				+ "{\"amount\":\"10.90\",\"unit\":\"MONTH\",\"every\":1}]";
		MvcTestResult below = e.post("/api/balances", cutsBody(e, "Below", cuts, "10.89", "80"));
		assertThat(below).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(below).bodyJson().extractingPath("$.error").isEqualTo("validation_error");
		assertThat(below).bodyJson().extractingPath("$.message").isEqualTo("lowLimit: must be at least the biggest cut");
		MvcTestResult equal = e.post("/api/balances", cutsBody(e, "Equal", cuts, "10.90", "80"));
		assertThat(equal).hasStatus(HttpStatus.CREATED);
		assertThat(equal).bodyJson().extractingPath("$.balance.lowLimit").isEqualTo("10.90");
	}

	@Test
	void editKeepsTheSeriesOfAnUnchangedCut() {
		activeUser("emp@example.com", Role.MEMBER);
		Client e = loggedIn("emp@example.com");
		e.post("/api/balances", body(e, "Twilio", "DAY", 1, null));
		String id = id();
		startedAgo("Twilio", 6, "80.00");
		String cutId = this.jdbc.queryForObject("SELECT id::text FROM balance_cuts", String.class);

		// Same cut (by id), only a new label: the series and the start point stay.
		String same = "[{\"id\":\"" + cutId + "\",\"label\":\"SMS\",\"amount\":\"6.40\",\"unit\":\"DAY\","
				+ "\"every\":1,\"nextCut\":null}]";
		MvcTestResult kept = e.put("/api/balances/" + id, cutsBody(e, "Twilio", same, "25", "80"));
		assertThat(kept).hasStatusOk();
		assertThat(kept).bodyJson().extractingPath("$.balance.cuts[0].id").isEqualTo(cutId);
		assertThat(kept).bodyJson().extractingPath("$.balance.cuts[0].label").isEqualTo("SMS");
		assertThat(kept).bodyJson().extractingPath("$.balance.startAmount").isEqualTo("80.00");
		assertThat(kept).bodyJson().extractingPath("$.balance.startDate").isEqualTo(TODAY.minusDays(6).toString());
		assertThat(kept).bodyJson().extractingPath("$.balance.guess").isEqualTo("41.60");
		assertThat(anchor(cutId)).isEqualTo(TODAY.minusDays(5));
		// Sending its next cut keeps the series too.
		String sameNext = same.replace("null}", "\"" + TODAY.plusDays(1) + "\"}");
		assertThat(e.put("/api/balances/" + id, cutsBody(e, "Twilio", sameNext, "25", "80"))).hasStatusOk();
		assertThat(anchor(cutId)).isEqualTo(TODAY.minusDays(5));

		// A new cut is added: today's guess becomes the start; the kept cut keeps its series.
		String added = same.replace("]", ",{\"amount\":\"1.00\",\"unit\":\"WEEK\",\"every\":1}]");
		MvcTestResult more = e.put("/api/balances/" + id, cutsBody(e, "Twilio", added, "25", "80"));
		assertThat(more).hasStatusOk();
		assertThat(more).bodyJson().extractingPath("$.balance.cuts.length()").isEqualTo(2);
		assertThat(more).bodyJson().extractingPath("$.balance.startAmount").isEqualTo("41.60");
		assertThat(more).bodyJson().extractingPath("$.balance.startDate").isEqualTo(TODAY.toString());
		assertThat(anchor(cutId)).isEqualTo(TODAY.minusDays(5));

		// Without the id the old cut is replaced by a new one.
		String replaced = "[{\"amount\":\"6.40\",\"unit\":\"DAY\",\"every\":1}]";
		MvcTestResult other = e.put("/api/balances/" + id, cutsBody(e, "Twilio", replaced, "25", "80"));
		assertThat(other).hasStatusOk();
		assertThat(this.jdbc.queryForObject("SELECT count(*) FROM balance_cuts WHERE id = ?::uuid", Integer.class, cutId))
			.isZero();
		assertThat(this.jdbc.queryForObject("SELECT count(*) FROM balance_cuts", Integer.class)).isEqualTo(1);

		// An id that is not one of its cuts: 400.
		MvcTestResult unknown = e.put("/api/balances/" + id, cutsBody(e, "Twilio", same, "25", "80"));
		assertThat(unknown).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(unknown).bodyJson().extractingPath("$.message").isEqualTo("cuts[0].id: not a cut of this balance");
	}

	@Test
	void oneToTenCuts() {
		activeUser("emp@example.com", Role.MEMBER);
		Client e = loggedIn("emp@example.com");
		MvcTestResult none = e.post("/api/balances", cutsBody(e, "None", "[]", "", "80"));
		assertThat(none).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(none).bodyJson().extractingPath("$.error").isEqualTo("validation_error");
		assertThat(none).bodyJson().extractingPath("$.message").asString().startsWith("cuts: ");
		String one = "{\"amount\":\"1.00\",\"unit\":\"MONTH\",\"every\":1}";
		MvcTestResult eleven = e.post("/api/balances",
				cutsBody(e, "Eleven", "[" + String.join(",", java.util.Collections.nCopies(11, one)) + "]", "", "80"));
		assertThat(eleven).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(eleven).bodyJson().extractingPath("$.message").asString().startsWith("cuts: ");
		MvcTestResult ten = e.post("/api/balances",
				cutsBody(e, "Ten", "[" + String.join(",", java.util.Collections.nCopies(10, one)) + "]", "", "80"));
		assertThat(ten).hasStatus(HttpStatus.CREATED);
		assertThat(ten).bodyJson().extractingPath("$.balance.nextCutAmount").isEqualTo("10.00");
		assertThat(ten).bodyJson().extractingPath("$.balance.perMonth").isEqualTo("10.00");
		// Each item is checked, with its path.
		MvcTestResult zero = e.post("/api/balances",
				cutsBody(e, "Zero", "[" + one + ",{\"amount\":\"0\",\"unit\":\"DAY\",\"every\":1}]", "", "80"));
		assertThat(zero).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(zero).bodyJson().extractingPath("$.message").asString().startsWith("cuts[1].amount: ");
		MvcTestResult noUnit = e.post("/api/balances",
				cutsBody(e, "NoUnit", "[" + one + ",{\"amount\":\"1\",\"every\":1}]", "", "80"));
		assertThat(noUnit).bodyJson().extractingPath("$.message").asString().startsWith("cuts[1].unit: ");
		MvcTestResult past = e.post("/api/balances", cutsBody(e, "Past",
				"[{\"amount\":\"1\",\"unit\":\"DAY\",\"every\":1,\"nextCut\":\"" + TODAY + "\"}]", "", "80"));
		assertThat(past).bodyJson().extractingPath("$.message").isEqualTo("cuts[0].nextCut: must be after today");
		MvcTestResult longLabel = e.post("/api/balances", cutsBody(e, "Long",
				"[{\"label\":\"" + "x".repeat(61) + "\",\"amount\":\"1\",\"unit\":\"DAY\",\"every\":1}]", "", "80"));
		assertThat(longLabel).bodyJson().extractingPath("$.message").asString().startsWith("cuts[0].label: ");
		assertThat(count("balances")).isEqualTo(1);
	}

	/** V41 moves each balance's single cut into balance_cuts (in a scratch schema with the old table). */
	@Test
	void migrationMovesTheSingleCut() throws Exception {
		String script = new ClassPathResource("db/migration/V41__balance_cuts.sql")
			.getContentAsString(StandardCharsets.UTF_8);
		this.jdbc.execute((ConnectionCallback<Void>) (con) -> {
			try (Statement st = con.createStatement()) {
				st.execute("DROP SCHEMA IF EXISTS v41_test CASCADE");
				st.execute("CREATE SCHEMA v41_test");
				st.execute("SET search_path TO v41_test");
				try {
					st.execute("CREATE TABLE balances (id UUID PRIMARY KEY, name VARCHAR(60) NOT NULL, "
							+ "cut NUMERIC(14,2) NOT NULL, repeat_unit VARCHAR(13) NOT NULL, repeat_every INT NOT NULL, "
							+ "anchor_date DATE NOT NULL)");
					st.execute("INSERT INTO balances VALUES ('00000000-0000-0000-0000-000000000001', 'A', 6.40, 'DAY', 1, "
							+ "'2026-12-10'), ('00000000-0000-0000-0000-000000000002', 'B', 10.90, 'MONTH', 1, "
							+ "'2027-01-13')");
					st.execute(script);
					try (ResultSet rs = st.executeQuery("SELECT b.name, c.position, c.label, c.amount, c.repeat_unit, "
							+ "c.repeat_every, c.anchor_date FROM balance_cuts c JOIN balances b ON b.id = c.balance_id "
							+ "ORDER BY b.name")) {
						List<String> rows = new java.util.ArrayList<>();
						while (rs.next()) {
							rows.add(rs.getString(1) + " " + rs.getInt(2) + " " + rs.getString(3) + " "
									+ rs.getBigDecimal(4) + " " + rs.getString(5) + " " + rs.getInt(6) + " "
									+ rs.getDate(7));
						}
						assertThat(rows).containsExactly("A 0 null 6.40 DAY 1 2026-12-10",
								"B 0 null 10.90 MONTH 1 2027-01-13");
					}
					try (ResultSet rs = st.executeQuery("SELECT count(*) FROM information_schema.columns WHERE "
							+ "table_schema = 'v41_test' AND table_name = 'balances' AND column_name IN "
							+ "('cut', 'repeat_unit', 'repeat_every', 'anchor_date')")) {
						rs.next();
						assertThat(rs.getInt(1)).isZero();
					}
				}
				finally {
					st.execute("RESET search_path");
					st.execute("DROP SCHEMA v41_test CASCADE");
				}
			}
			return null;
		});
	}

	/** Moves the start point and every cut back by some days; returns today's guess. */
	private String guessAfterMovingBack(Client client, String id, int days) throws Exception {
		this.jdbc.update("UPDATE balances SET start_date = start_date - ?", days);
		this.jdbc.update("UPDATE balance_events SET event_date = event_date - ?", days);
		this.jdbc.update("UPDATE balance_cuts SET anchor_date = anchor_date - ?", days);
		return com.jayway.jsonpath.JsonPath.read(client.get("/api/balances/" + id).getResponse().getContentAsString(),
				"$.balance.guess");
	}

	private LocalDate anchor(String cutId) {
		return this.jdbc.queryForObject("SELECT anchor_date FROM balance_cuts WHERE id = ?::uuid", LocalDate.class, cutId);
	}

	private String cutsBody(Client client, String name, String cuts, String lowLimit, String start) {
		return "{\"name\":\"" + name + "\",\"website\":null,\"categoryId\":\"" + food() + "\",\"cuts\":" + cuts
				+ ",\"startAmount\":\"" + start + "\",\"lowLimit\":\"" + lowLimit + "\",\"warnDays\":7,"
				+ "\"fileIds\":[\"" + proof(client) + "\"]}";
	}

	private void startedAgo(String name, int days, String amount) {
		this.jdbc.update("UPDATE balances SET start_date = ?, start_amount = ?::numeric WHERE name = ?",
				TODAY.minusDays(days), amount, name);
		this.jdbc.update("UPDATE balance_cuts SET anchor_date = ? WHERE balance_id = (SELECT id FROM balances "
				+ "WHERE name = ?)", TODAY.minusDays(days - 1), name);
		this.jdbc.update("UPDATE balance_events SET event_date = ? WHERE balance_id = (SELECT id FROM balances "
				+ "WHERE name = ?)", TODAY.minusDays(days), name);
	}

	/** A new proof file is uploaded each time (create needs one; edit ignores it). */
	private String body(Client client, String name, String unit, int every, String nextCut) {
		return bodyNoProof(name, unit, every, nextCut).replace("}", ",\"fileIds\":[\"" + proof(client) + "\"]}");
	}

	private String bodyNoProof(String name, String unit, int every, String nextCut) {
		return "{\"name\":\"" + name + "\",\"website\":\"https://www.twilio.com/console\",\"categoryId\":\"" + food()
				+ "\",\"cuts\":[{\"amount\":\"6.40\",\"unit\":\"" + unit + "\",\"every\":" + every
				+ ((nextCut != null) ? ",\"nextCut\":\"" + nextCut + "\"" : "") + "}],\"startAmount\":\"80\","
				+ "\"lowLimit\":\"25\",\"warnDays\":7}";
	}

	private static String proof(Client client) {
		return FilesIntegrationTests.uploadedId(client.upload("r.pdf", "application/pdf", TestFiles.PDF));
	}

	private static String recharge(String amount, LocalDate date, String file, String note) {
		return "{\"amount\":\"" + amount + "\",\"date\":\"" + date + "\",\"fileIds\":[\"" + file + "\"]"
				+ ((note != null) ? ",\"note\":\"" + note + "\"" : "") + "}";
	}

	private String food() {
		return this.jdbc.queryForObject("SELECT id::text FROM categories WHERE name = 'Food'", String.class);
	}

	private String id() {
		return this.jdbc.queryForObject("SELECT id::text FROM balances ORDER BY created_at DESC LIMIT 1", String.class);
	}

	private String id(String name) {
		return this.jdbc.queryForObject("SELECT id::text FROM balances WHERE name = ?", String.class, name);
	}

	private int count(String table) {
		return this.jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
	}

	private int alerts(User user, String kind) {
		return this.jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ? AND kind = ?",
				Integer.class, user.getId(), kind);
	}

}
