package com.nordencapital.spine;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.nordencapital.spine.IntegrationTestBase.Client;
import com.nordencapital.spine.alert.AlertService;
import com.nordencapital.spine.balance.BalanceService;
import com.nordencapital.spine.category.CategoryRepository;
import com.nordencapital.spine.category.CategoryService;
import com.nordencapital.spine.logo.LogoService;
import com.nordencapital.spine.transaction.CommentService;
import com.nordencapital.spine.transaction.TransactionService;
import com.nordencapital.spine.user.Actors;
import com.nordencapital.spine.user.Role;
import com.nordencapital.spine.user.User;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Balance reminders (remindDays): the default [7, 3, 1], none with [], the checks, and the
 * hourly job with a fixed clock: only the smallest day that applies is sent, each once.
 */
class BalanceRemindersIntegrationTests extends IntegrationTestBase {

	private static final ZoneId ZONE = ZoneId.of("Africa/Casablanca");

	private static final LocalDate TODAY = LocalDate.now(ZONE);

	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH);

	@Autowired
	private CategoryRepository categories;

	@Autowired
	private CategoryService categoryService;

	@Autowired
	private LogoService logos;

	@Autowired
	private AlertService alerts;

	@Autowired
	private TransactionService transactions;

	@Autowired
	private CommentService comments;

	@Autowired
	private Actors actors;

	@Test
	void defaultIsSevenThreeOneAndEmptyMeansNone() {
		User emp = activeUser("emp@example.com", Role.MEMBER);
		Client e = loggedIn("emp@example.com");

		// Missing or null: [7, 3, 1].
		MvcTestResult missing = e.post("/api/balances", body(e, "Missing", "80", null));
		assertThat(missing).hasStatus(HttpStatus.CREATED);
		assertThat(missing).bodyJson().extractingPath("$.balance.remindDays").isEqualTo(List.of(7, 3, 1));
		MvcTestResult nulled = e.post("/api/balances", body(e, "Null", "80", "null"));
		assertThat(nulled).bodyJson().extractingPath("$.balance.remindDays").isEqualTo(List.of(7, 3, 1));
		assertThat(e.get("/api/balances")).bodyJson().extractingPath("$.items[0].remindDays")
			.isEqualTo(List.of(7, 3, 1));

		// Sent in any order: biggest first.
		MvcTestResult sorted = e.post("/api/balances", body(e, "Sorted", "80", "[1,5,3]"));
		assertThat(sorted).bodyJson().extractingPath("$.balance.remindDays").isEqualTo(List.of(5, 3, 1));

		// []: no reminders, and no AMBER from them (no limit here), even 2 days before empty.
		MvcTestResult none = e.post("/api/balances", body(e, "None", "12.80", "[]"));
		assertThat(none).hasStatus(HttpStatus.CREATED);
		assertThat(none).bodyJson().extractingPath("$.balance.remindDays").isEqualTo(List.of());
		assertThat(none).bodyJson().extractingPath("$.balance.daysLeft").isEqualTo(2);
		assertThat(none).bodyJson().extractingPath("$.balance.urgency").isEqualTo("GREEN");
		jobAt(TODAY).runAlerts();
		jobAt(TODAY.plusDays(1)).runAlerts();
		assertThat(soonAlerts(emp)).isZero();

		// Edit to [] and back.
		String id = id("Missing");
		MvcTestResult cleared = e.put("/api/balances/" + id, body(e, "Missing", "80", "[]"));
		assertThat(cleared).hasStatusOk();
		assertThat(cleared).bodyJson().extractingPath("$.balance.remindDays").isEqualTo(List.of());
		MvcTestResult again = e.put("/api/balances/" + id, body(e, "Missing", "80", "[2]"));
		assertThat(again).bodyJson().extractingPath("$.balance.remindDays").isEqualTo(List.of(2));
		assertThat(this.jdbc.queryForObject("SELECT remind_days::text FROM balances WHERE id = ?::uuid", String.class,
				id)).isEqualTo("{2}");
	}

	@Test
	void remindDaysAreChecked() {
		activeUser("emp@example.com", Role.MEMBER);
		Client e = loggedIn("emp@example.com");
		assertBad(e.post("/api/balances", body(e, "Six", "80", "[1,2,3,4,5,6]")), "remindDays: up to 5 days");
		assertBad(e.post("/api/balances", body(e, "Zero", "80", "[7,0]")), "remindDays: each must be 1 to 365");
		assertBad(e.post("/api/balances", body(e, "Big", "80", "[366]")), "remindDays: each must be 1 to 365");
		assertBad(e.post("/api/balances", body(e, "Neg", "80", "[-1]")), "remindDays: each must be 1 to 365");
		assertBad(e.post("/api/balances", body(e, "NullItem", "80", "[3,null]")), "remindDays: each must be 1 to 365");
		assertBad(e.post("/api/balances", body(e, "Twice", "80", "[3,7,3]")), "remindDays: no duplicates");
		assertThat(count("balances")).isZero();
		// Five, 1 and 365 are fine.
		assertThat(e.post("/api/balances", body(e, "Five", "80", "[1,2,3,4,365]"))).hasStatus(HttpStatus.CREATED);
		// Edit checks too.
		assertBad(e.put("/api/balances/" + id("Five"), body(e, "Five", "80", "[1,1]")), "remindDays: no duplicates");
	}

	@Test
	void eachReminderOnceAsTheDaysGoBy() {
		User boss = activeUser("boss@example.com", Role.OWNER);
		User emp = activeUser("emp@example.com", Role.MEMBER);
		Client e = loggedIn("emp@example.com");
		// $80, $6.40 every day from tomorrow: empty on the 13th cut (TODAY + 13).
		MvcTestResult created = e.post("/api/balances", body(e, "Twilio", "80", null));
		assertThat(created).bodyJson().extractingPath("$.balance.daysLeft").isEqualTo(13);
		LocalDate empty = TODAY.plusDays(13);
		assertThat(soonAlerts(emp)).isZero();

		// 7 days left: the "7 days" one, once.
		jobAt(TODAY.plusDays(6)).runAlerts();
		jobAt(TODAY.plusDays(6)).runAlerts();
		assertThat(soonAlerts(emp)).isEqualTo(1);
		assertThat(soonAlerts(boss)).isEqualTo(1);
		assertThat(newest(emp, "soon-" + empty + "-7")).containsExactly("Twilio runs out in 7 days",
				"Around " + DAY.format(empty) + ". Guessed balance: $41.60. Time to top it up.");
		// 6, 5 and 4 days left: nothing new.
		for (int day = 7; day <= 9; day++) {
			jobAt(TODAY.plusDays(day)).runAlerts();
		}
		assertThat(soonAlerts(emp)).isEqualTo(1);

		// 3 days left: the "3 days" one, once.
		jobAt(TODAY.plusDays(10)).runAlerts();
		jobAt(TODAY.plusDays(10)).runAlerts();
		assertThat(soonAlerts(emp)).isEqualTo(2);
		assertThat(newest(emp, "soon-" + empty + "-3")).containsExactly("Twilio runs out in 3 days",
				"Around " + DAY.format(empty) + ". Guessed balance: $16.00. Time to top it up.");
		// 2 days left: nothing new.
		jobAt(TODAY.plusDays(11)).runAlerts();
		assertThat(soonAlerts(emp)).isEqualTo(2);

		// 1 day left: "tomorrow", with the cut of the empty date, once.
		jobAt(TODAY.plusDays(12)).runAlerts();
		jobAt(TODAY.plusDays(12)).runAlerts();
		assertThat(soonAlerts(emp)).isEqualTo(3);
		assertThat(newest(emp, "soon-" + empty + "-1")).containsExactly("Twilio runs out tomorrow",
				"The $6.40 cut on " + DAY.format(empty) + " can fail. Top it up today.");
		assertThat(soonAlerts(boss)).isEqualTo(3);
		assertThat(this.jdbc.queryForList("SELECT DISTINCT substring(dedupe_key from 'soon-.*') FROM notifications "
				+ "WHERE kind = 'BALANCE_SOON' ORDER BY 1", String.class))
			.containsExactly("soon-" + empty + "-1", "soon-" + empty + "-3", "soon-" + empty + "-7");

		// A new empty date (a new cut that moves it, same start point) arms them again.
		String id = id("Twilio");
		this.jdbc.update("UPDATE balance_cuts SET anchor_date = anchor_date + 1 WHERE balance_id = ?::uuid", id);
		jobAt(TODAY.plusDays(12)).runAlerts();
		assertThat(soonAlerts(emp)).isEqualTo(4);
		assertThat(newest(emp, "soon-" + empty.plusDays(1) + "-3").get(0)).isEqualTo("Twilio runs out in 2 days");
	}

	@Test
	void foundTwoDaysBeforeEmptyOnlyTheThreeDayOne() {
		User emp = activeUser("emp@example.com", Role.MEMBER);
		Client e = loggedIn("emp@example.com");
		// $12.80, $6.40 a day: empty in 2 days.
		MvcTestResult created = e.post("/api/balances", body(e, "Twilio", "12.80", null));
		assertThat(created).bodyJson().extractingPath("$.balance.daysLeft").isEqualTo(2);
		assertThat(created).bodyJson().extractingPath("$.balance.urgency").isEqualTo("AMBER");
		jobAt(TODAY).runAlerts();
		assertThat(soonAlerts(emp)).isEqualTo(1);
		assertThat(newest(emp, "soon-" + TODAY.plusDays(2) + "-3").get(0)).isEqualTo("Twilio runs out in 2 days");
		assertThat(this.jdbc.queryForObject("SELECT dedupe_key FROM notifications WHERE kind = 'BALANCE_SOON'",
				String.class)).endsWith("soon-" + TODAY.plusDays(2) + "-3");
		// The skipped "7 days" one never comes; the next is "tomorrow".
		jobAt(TODAY.plusDays(1)).runAlerts();
		assertThat(soonAlerts(emp)).isEqualTo(2);
		assertThat(newest(emp, "soon-" + TODAY.plusDays(2) + "-1").get(0)).isEqualTo("Twilio runs out tomorrow");
		assertThat(this.jdbc.queryForObject(
				"SELECT count(*) FROM notifications WHERE kind = 'BALANCE_SOON' AND dedupe_key LIKE '%-7'",
				Integer.class)).isZero();
	}

	/** V42 gives every balance {7,3,1} and drops warn_days (in a scratch schema with the old table). */
	@Test
	void migrationGivesSevenThreeOne() throws Exception {
		String script = new ClassPathResource("db/migration/V42__balance_remind_days.sql")
			.getContentAsString(StandardCharsets.UTF_8);
		this.jdbc.execute((ConnectionCallback<Void>) (con) -> {
			try (Statement st = con.createStatement()) {
				st.execute("DROP SCHEMA IF EXISTS v42_test CASCADE");
				st.execute("CREATE SCHEMA v42_test");
				st.execute("SET search_path TO v42_test");
				try {
					st.execute("CREATE TABLE balances (id UUID PRIMARY KEY, name VARCHAR(60) NOT NULL, "
							+ "warn_days INT NOT NULL DEFAULT 7)");
					st.execute("INSERT INTO balances VALUES ('00000000-0000-0000-0000-000000000001', 'A', 7), "
							+ "('00000000-0000-0000-0000-000000000002', 'B', 14)");
					st.execute(script);
					try (ResultSet rs = st.executeQuery("SELECT name, remind_days::text FROM balances ORDER BY name")) {
						List<String> rows = new ArrayList<>();
						while (rs.next()) {
							rows.add(rs.getString(1) + " " + rs.getString(2));
						}
						assertThat(rows).containsExactly("A {7,3,1}", "B {7,3,1}");
					}
					try (ResultSet rs = st.executeQuery("SELECT count(*) FROM information_schema.columns WHERE "
							+ "table_schema = 'v42_test' AND table_name = 'balances' AND column_name = 'warn_days'")) {
						rs.next();
						assertThat(rs.getInt(1)).isZero();
					}
					// A new row gets the default too.
					st.execute("INSERT INTO balances (id, name) VALUES ('00000000-0000-0000-0000-000000000003', 'C')");
					try (ResultSet rs = st.executeQuery("SELECT remind_days::text FROM balances WHERE name = 'C'")) {
						rs.next();
						assertThat(rs.getString(1)).isEqualTo("{7,3,1}");
					}
				}
				finally {
					st.execute("RESET search_path");
					st.execute("DROP SCHEMA v42_test CASCADE");
				}
			}
			return null;
		});
	}

	/** The balance job with the clock at noon (Morocco) of that day. */
	private BalanceService jobAt(LocalDate day) {
		Clock clock = Clock.fixed(day.atTime(12, 0).atZone(ZONE).toInstant(), ZONE);
		return new BalanceService(this.jdbc, this.categories, this.categoryService, this.users, this.logos,
				this.alerts, this.transactions, this.comments, this.actors, this.transaction, clock);
	}

	private static void assertBad(MvcTestResult result, String message) {
		assertThat(result).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(result).bodyJson().extractingPath("$.error").isEqualTo("validation_error");
		assertThat(result).bodyJson().extractingPath("$.message").isEqualTo(message);
	}

	/** $6.40 a day from tomorrow, no low limit; remindDays as raw JSON (null = not sent). */
	private String body(Client client, String name, String start, String remindDays) {
		String food = this.jdbc.queryForObject("SELECT id::text FROM categories WHERE name = 'Food'", String.class);
		String file = FilesIntegrationTests.uploadedId(client.upload("r.pdf", "application/pdf", TestFiles.PDF));
		return "{\"name\":\"" + name + "\",\"website\":null,\"categoryId\":\"" + food + "\","
				+ "\"cuts\":[{\"amount\":\"6.40\",\"unit\":\"DAY\",\"every\":1}],\"startAmount\":\"" + start + "\","
				+ ((remindDays != null) ? "\"remindDays\":" + remindDays + "," : "") + "\"fileIds\":[\"" + file
				+ "\"]}";
	}

	/** Title and body of the person's reminder whose key ends with this. */
	private List<String> newest(User user, String keyEnd) {
		return this.jdbc.queryForObject("SELECT title, body FROM notifications WHERE user_id = ? AND kind = "
				+ "'BALANCE_SOON' AND dedupe_key LIKE ?", (rs, n) -> List.of(rs.getString(1), rs.getString(2)),
				user.getId(), "%" + keyEnd);
	}

	private int soonAlerts(User user) {
		return this.jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ? AND kind = ?",
				Integer.class, user.getId(), BalanceService.BALANCE_SOON);
	}

	private String id(String name) {
		return this.jdbc.queryForObject("SELECT id::text FROM balances WHERE name = ?", String.class, name);
	}

	private int count(String table) {
		return this.jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
	}

}
