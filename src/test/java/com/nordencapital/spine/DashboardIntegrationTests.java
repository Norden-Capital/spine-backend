package com.nordencapital.spine;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.nordencapital.spine.user.Role;
import com.nordencapital.spine.user.User;

import static org.assertj.core.api.Assertions.assertThat;

/** GET /api/reports/dashboard, with the clock stopped (Morocco day). */
@Import(DashboardIntegrationTests.StoppedClock.class)
class DashboardIntegrationTests extends IntegrationTestBase {

	private static final ZoneId MOROCCO = ZoneId.of("Africa/Casablanca");

	private static final String URL = "/api/reports/dashboard";

	@Autowired
	private SettableClock clock;

	private User boss;

	private User emp;

	private Client b;

	private Client e;

	private UUID food;

	private UUID salary;

	@BeforeEach
	void people() {
		today("2026-12-25");
		this.boss = activeUser("boss@example.com", Role.OWNER);
		this.emp = activeUser("emp@example.com", Role.MEMBER);
		this.b = loggedIn("boss@example.com");
		this.e = loggedIn("emp@example.com");
		this.food = this.jdbc.queryForObject("SELECT id FROM categories WHERE name = 'Food'", UUID.class);
		this.salary = UUID.fromString(incomeCategory("Client payment"));
	}

	// ---- totals and comparison ----

	@Test
	void theCurrentMonthIsComparedWithTheSameDays() {
		expense("100.50", "2026-12-01", this.food, this.emp);
		expense("20.25", "2026-12-25", this.food, this.boss);
		income("500", "2026-12-10");
		expense("40", "2026-11-01", this.food, this.emp);
		expense("7", "2026-11-25", this.food, this.emp);
		expense("1000", "2026-11-26", this.food, this.emp); // after the same day
		expense("2000", "2026-10-31", this.food, this.emp);
		income("9", "2026-11-02"); // not an expense

		String json = ok(this.b, "");
		eq(json, "$.period", "MONTH");
		eq(json, "$.from", "2026-12-01");
		eq(json, "$.to", "2026-12-31");
		eq(json, "$.today", "2026-12-25");
		eq(json, "$.current", true);
		eq(json, "$.count", 2);
		eq(json, "$.totals.in", "500.00");
		eq(json, "$.totals.out", "120.75");
		eq(json, "$.totals.net", "379.25");
		eq(json, "$.previous.from", "2026-11-01");
		eq(json, "$.previous.to", "2026-11-25");
		eq(json, "$.previous.out", "47.00");
		eq(json, "$.previous.in", "9.00");
		eq(json, "$.incomeCount", 1);
		// Any day of the period, also a coming one, is the same period.
		assertThat(ok(this.b, "?period=MONTH&date=2026-12-31")).isEqualTo(json);
	}

	@Test
	void aLongMonthIsCappedAtTheEndOfAShorterOne() {
		expense("3", "2026-02-28", this.food, this.emp);
		expense("5", "2026-03-01", this.food, this.emp);
		today("2026-03-31");
		String json = ok(this.b, "");
		eq(json, "$.previous.from", "2026-02-01");
		eq(json, "$.previous.to", "2026-02-28");
		eq(json, "$.previous.out", "3.00");
	}

	@Test
	void aFinishedPeriodIsComparedWithTheWholeOneBefore() {
		expense("10", "2026-11-30", this.food, this.emp);
		expense("4", "2026-10-31", this.food, this.emp);
		String json = ok(this.b, "?date=2026-11-10");
		eq(json, "$.from", "2026-11-01");
		eq(json, "$.to", "2026-11-30");
		eq(json, "$.current", false);
		eq(json, "$.totals.out", "10.00");
		eq(json, "$.previous.from", "2026-10-01");
		eq(json, "$.previous.to", "2026-10-31");
		eq(json, "$.previous.out", "4.00");
		// The months end with the period; "coming" stays about today.
		eq(json, "$.months[0].month", "2025-12");
		eq(json, "$.months[11].month", "2026-11");
		eq(json, "$.coming.from", "2026-12-25");
	}

	@Test
	void quarterAndYear() {
		today("2026-11-15"); // day 46 of Q4, day 319 of the year
		expense("1", "2026-10-01", this.food, this.emp);
		expense("2", "2026-11-15", this.food, this.emp);
		expense("4", "2026-08-15", this.food, this.emp); // day 46 of Q3
		expense("8", "2026-08-16", this.food, this.emp);
		expense("16", "2025-11-15", this.food, this.emp);
		expense("32", "2025-11-16", this.food, this.emp);

		String quarter = ok(this.b, "?period=QUARTER");
		eq(quarter, "$.from", "2026-10-01");
		eq(quarter, "$.to", "2026-12-31");
		eq(quarter, "$.totals.out", "3.00");
		eq(quarter, "$.count", 2);
		eq(quarter, "$.previous.from", "2026-07-01");
		eq(quarter, "$.previous.to", "2026-08-15");
		eq(quarter, "$.previous.out", "4.00");
		eq(quarter, "$.months[11].month", "2026-11"); // never after this month

		String year = ok(this.b, "?period=YEAR");
		eq(year, "$.from", "2026-01-01");
		eq(year, "$.to", "2026-12-31");
		eq(year, "$.totals.out", "15.00");
		eq(year, "$.previous.from", "2025-01-01");
		eq(year, "$.previous.to", "2025-11-15");
		eq(year, "$.previous.out", "16.00");

		String lastYear = ok(this.b, "?period=YEAR&date=2025-06-01");
		eq(lastYear, "$.totals.out", "48.00");
		eq(lastYear, "$.previous.to", "2024-12-31");
		eq(lastYear, "$.months[11].month", "2025-12");

		String q3 = ok(this.b, "?period=QUARTER&date=2026-09-30");
		eq(q3, "$.from", "2026-07-01");
		eq(q3, "$.to", "2026-09-30");
		eq(q3, "$.previous.from", "2026-04-01");
		eq(q3, "$.previous.to", "2026-06-30");
		eq(q3, "$.months[11].month", "2026-09");
	}

	@Test
	void aFreeRangeIsComparedWithTheSameNumberOfDaysBefore() {
		expense("1", "2026-11-20", this.food, this.emp); // first day
		expense("2", "2026-12-05", this.food, this.boss); // last day
		income("50", "2026-12-01");
		expense("100", "2026-12-06", this.food, this.emp); // after
		expense("4", "2026-11-19", this.food, this.emp); // last day before
		expense("8", "2026-11-04", this.food, this.emp); // 16 days before
		expense("200", "2026-11-03", this.food, this.emp); // too old

		String json = ok(this.b, "?from=2026-11-20&to=2026-12-05");
		eq(json, "$.period", "CUSTOM");
		eq(json, "$.from", "2026-11-20");
		eq(json, "$.to", "2026-12-05");
		eq(json, "$.current", false);
		eq(json, "$.count", 2);
		eq(json, "$.totals.out", "3.00");
		eq(json, "$.totals.in", "50.00");
		eq(json, "$.previous.from", "2026-11-04");
		eq(json, "$.previous.to", "2026-11-19");
		eq(json, "$.previous.out", "12.00");
		eq(json, "$.categories[0].out", "3.00");
		eq(json, "$.categories[0].previousOut", "12.00");
		eq(json, "$.months[11].month", "2026-12");
		eq(json, "$.daily.current.length()", 16);
		eq(json, "$.daily.previous.length()", 16);
		eq(json, "$.daily.current[15].out", "2.00");
		eq(json, "$.daily.previous[0].out", "8.00");
		sumsMatchTheTotals(json);

		// One day, today: compared with yesterday.
		String one = ok(this.b, "?from=2026-12-25&to=2026-12-25");
		eq(one, "$.previous.from", "2026-12-24");
		eq(one, "$.previous.to", "2026-12-24");
		eq(one, "$.daily.current.length()", 1);

		// A long one has no days, like a year.
		String all = ok(this.b, "?from=2026-01-01&to=2026-12-25");
		eq(all, "$.totals.out", "315.00");
		eq(all, "$.daily.current.length()", 0);
		eq(all, "$.daily.previous.length()", 0);
	}

	@Test
	void twelveMonthsAcrossAYearChangeWithEmptyOnes() {
		today("2026-03-10");
		expense("999", "2025-03-31", this.food, this.emp); // too old
		expense("5", "2025-04-01", this.food, this.emp);
		expense("6", "2025-12-31", this.food, this.emp);
		income("70", "2026-01-01");
		expense("8.10", "2026-03-10", this.food, this.emp);
		String json = ok(this.b, "");
		eq(json, "$.months[*].month", List.of("2025-04", "2025-05", "2025-06", "2025-07", "2025-08", "2025-09",
				"2025-10", "2025-11", "2025-12", "2026-01", "2026-02", "2026-03"));
		eq(json, "$.months[*].out", List.of("5.00", "0.00", "0.00", "0.00", "0.00", "0.00", "0.00", "0.00", "6.00",
				"0.00", "0.00", "8.10"));
		eq(json, "$.months[9].in", "70.00");
		eq(json, "$.months[8].in", "0.00");
	}

	@Test
	void theDayIsTheMoroccoDay() {
		this.clock.now = Instant.parse("2026-06-30T23:30:00Z"); // 00:30 on 1 July in Morocco
		String json = ok(this.b, "");
		eq(json, "$.today", "2026-07-01");
		eq(json, "$.from", "2026-07-01");
		eq(json, "$.previous.to", "2026-06-01");
	}

	// ---- categories and people ----

	@Test
	void categoriesWithSubcategoriesAndTheRangeBefore() {
		UUID lunch = subcategory("Lunch", this.food);
		UUID old = subcategory("Old", this.food);
		expense("10", "2026-12-02", this.food, this.emp);
		expense("30", "2026-12-03", lunch, this.emp);
		expense("15", "2026-12-04", lunch, this.boss);
		expense("12", "2026-11-25", lunch, this.boss);
		expense("50", "2026-11-26", lunch, this.boss); // after the same day
		expense("99", "2026-11-05", old, this.boss); // nothing this month: not listed
		income("500", "2026-12-10");

		String json = ok(this.b, "");
		eq(json, "$.categories.length()", 2);
		eq(json, "$.categories[0].id", lunch.toString());
		eq(json, "$.categories[0].name", "Lunch");
		eq(json, "$.categories[0].icon", "utensils");
		eq(json, "$.categories[0].parentName", "Food");
		eq(json, "$.categories[0].out", "45.00");
		eq(json, "$.categories[0].previousOut", "12.00");
		eq(json, "$.categories[1].name", "Food");
		eq(json, "$.categories[1].parentName", null);
		eq(json, "$.categories[1].out", "10.00");
		eq(json, "$.categories[1].previousOut", "0.00");
		eq(json, "$.previous.out", "111.00");
	}

	@Test
	void incomeWithItsCategoriesAndTheRangeBefore() {
		UUID agency = subcategory("Agency", this.salary);
		this.jdbc.update("UPDATE categories SET kind = 'INCOME' WHERE id = ?", agency);
		income("100", "2026-12-01");
		transaction("INCOME", "250.50", "2026-12-24", agency, this.emp);
		transaction("INCOME", "50", "2026-12-25", agency, this.emp);
		transaction("INCOME", "80", "2026-11-25", agency, this.emp);
		transaction("INCOME", "1000", "2026-11-26", agency, this.emp); // after the same day
		expense("30", "2026-12-02", this.food, this.emp);

		for (Client c : List.of(this.b, this.e)) {
			String json = ok(c, "");
			eq(json, "$.incomeCount", 3);
			eq(json, "$.count", 1);
			eq(json, "$.previous.in", "80.00");
			eq(json, "$.previous.out", "0.00");
			eq(json, "$.incomeCategories.length()", 2);
			eq(json, "$.incomeCategories[0].id", agency.toString());
			eq(json, "$.incomeCategories[0].name", "Agency");
			eq(json, "$.incomeCategories[0].icon", "utensils");
			eq(json, "$.incomeCategories[0].parentName", "Client payment");
			eq(json, "$.incomeCategories[0].in", "300.50");
			eq(json, "$.incomeCategories[0].previousIn", "80.00");
			eq(json, "$.incomeCategories[1].name", "Client payment");
			eq(json, "$.incomeCategories[1].parentName", null);
			eq(json, "$.incomeCategories[1].in", "100.00");
			eq(json, "$.incomeCategories[1].previousIn", "0.00");
			eq(json, "$.categories[*].name", List.of("Food"));
		}
		// A finished month: the whole month before, which had no income.
		String november = ok(this.b, "?date=2026-11-01");
		eq(november, "$.totals.in", "1080.00");
		eq(november, "$.previous.in", "0.00");
	}

	@Test
	void aPeriodWithoutIncome() {
		expense("30", "2026-12-02", this.food, this.emp);
		income("70", "2026-11-02"); // only the range before
		String json = ok(this.b, "");
		eq(json, "$.incomeCount", 0);
		eq(json, "$.incomeCategories", List.of());
		eq(json, "$.totals.in", "0.00");
		eq(json, "$.totals.net", "-30.00");
		eq(json, "$.previous.in", "70.00");
	}

	@Test
	void theFiveBiggestExpenses() {
		UUID lunch = subcategory("Lunch", this.food);
		// Already looked up (nothing is fetched in the test).
		this.jdbc.update("INSERT INTO logos (domain, status, icon_url, fetched_at, retry_after) VALUES ('acme.test', "
				+ "'OK', 'https://acme.test/icon.png', '2026-12-25', '2027-06-01')");
		UUID top = expense("90", "2026-12-02", lunch, this.emp);
		this.jdbc.update("UPDATE transactions SET description = 'Team lunch', website = 'acme.test' WHERE id = ?", top);
		UUID older = expense("50", "2026-12-03", this.food, this.emp);
		UUID newer = expense("50", "2026-12-04", this.food, this.boss);
		UUID unnamed = expense("40", "2026-12-01", lunch, this.emp);
		this.jdbc.update("UPDATE transactions SET description = '' WHERE id = ?", unnamed);
		UUID fifth = expense("9.99", "2026-12-25", this.food, this.emp);
		expense("9.98", "2026-12-25", this.food, this.emp); // sixth
		expense("500", "2026-11-30", this.food, this.emp); // another month
		trash("transactions", expense("600", "2026-12-05", this.food, this.emp));
		income("700", "2026-12-05");

		String json = ok(this.e, "");
		eq(json, "$.biggest[*].id", List.of(top.toString(), newer.toString(), older.toString(), unnamed.toString(),
				fifth.toString()));
		eq(json, "$.biggest[*].amount", List.of("90.00", "50.00", "50.00", "40.00", "9.99"));
		eq(json, "$.biggest[0].title", "Team lunch");
		eq(json, "$.biggest[0].date", "2026-12-02");
		eq(json, "$.biggest[0].categoryName", "Lunch");
		eq(json, "$.biggest[0].parentName", "Food");
		eq(json, "$.biggest[0].icon", "utensils");
		eq(json, "$.biggest[0].logoUrls[0]", "https://acme.test/icon.png");
		eq(json, "$.biggest[1].categoryName", "Food");
		eq(json, "$.biggest[1].parentName", null);
		eq(json, "$.biggest[1].logoUrls", List.of());
		eq(json, "$.biggest[3].title", "Lunch"); // no description: the category, like the list
	}

	@Test
	void everyDayOfTheMonthAndTheWholeOneBefore() {
		expense("10.10", "2026-12-01", this.food, this.emp);
		expense("5", "2026-12-25", this.food, this.emp);
		expense("6.05", "2026-12-25", this.food, this.boss);
		income("300", "2026-12-25");
		income("20", "2026-12-03");
		expense("7", "2026-11-01", this.food, this.emp);
		expense("8", "2026-11-30", this.food, this.emp); // after the same day: in the chart all the same

		String json = ok(this.e, "");
		eq(json, "$.daily.current.length()", 25); // up to today
		eq(json, "$.daily.current[0].date", "2026-12-01");
		eq(json, "$.daily.current[0].out", "10.10");
		eq(json, "$.daily.current[0].in", "0.00");
		eq(json, "$.daily.current[1].date", "2026-12-02");
		eq(json, "$.daily.current[1].out", "0.00");
		eq(json, "$.daily.current[24].date", "2026-12-25");
		eq(json, "$.daily.current[24].out", "11.05");
		eq(json, "$.daily.current[24].in", "300.00");
		sumsMatchTheTotals(json);
		eq(json, "$.daily.previous.length()", 30);
		eq(json, "$.daily.previous[0].date", "2026-11-01");
		eq(json, "$.daily.previous[0].out", "7.00");
		eq(json, "$.daily.previous[29].date", "2026-11-30");
		eq(json, "$.daily.previous[29].out", "8.00");
		eq(json, "$.previous.out", "7.00");

		String november = ok(this.b, "?date=2026-11-15"); // finished: all its days
		eq(november, "$.daily.current.length()", 30);
		eq(november, "$.daily.previous.length()", 31);
		sumsMatchTheTotals(november);

		String quarter = ok(this.b, "?period=QUARTER");
		eq(quarter, "$.daily.current.length()", 86); // 31 + 30 + 25
		eq(quarter, "$.daily.previous.length()", 92);
		eq(quarter, "$.daily.previous[0].date", "2026-07-01");
		sumsMatchTheTotals(quarter);

		String year = ok(this.b, "?period=YEAR");
		eq(year, "$.daily.current", List.of());
		eq(year, "$.daily.previous", List.of());
	}

	private static void sumsMatchTheTotals(String json) {
		for (String side : List.of("out", "in")) {
			List<String> days = JsonPath.read(json, "$.daily.current[*]." + side);
			BigDecimal sum = days.stream().map(BigDecimal::new).reduce(BigDecimal.ZERO, BigDecimal::add);
			eq(json, "$.totals." + side, sum.toPlainString());
		}
	}

	@Test
	void everyoneSeesThePeople() {
		expense("10", "2026-12-02", this.food, this.boss);
		expense("30", "2026-12-03", this.food, this.emp);
		expense("5", "2026-12-04", this.food, this.emp);
		income("500", "2026-12-10"); // by the boss: not an expense

		String owner = ok(this.b, "");
		eq(owner, "$.members.length()", 2);
		eq(owner, "$.members[0].user.id", this.emp.getId().toString());
		eq(owner, "$.members[0].user.name", "emp@example.com");
		eq(owner, "$.members[0].user.avatarSeed", this.emp.getId().toString());
		eq(owner, "$.members[0].out", "35.00");
		eq(owner, "$.members[1].out", "10.00");

		String member = ok(this.e, "");
		eq(member, "$.members.length()", 2);
		eq(member, "$.members[0].user.id", this.emp.getId().toString());
		eq(member, "$.members[0].out", "35.00");
		eq(member, "$.members[1].user.id", this.boss.getId().toString());
		eq(member, "$.members[1].out", "10.00");
		eq(member, "$.totals.out", "45.00");
	}

	// ---- never counted ----

	@Test
	void thePrivateWalletAndTheTrashNeverCount() {
		// The wallet of both people: a transaction and a repeat.
		for (User user : List.of(this.boss, this.emp)) {
			UUID category = UUID.randomUUID();
			this.jdbc.update("INSERT INTO wallet_categories (id, user_id, name, icon, position, kind, created_at, "
					+ "updated_at) VALUES (?, ?, 'Secret', 'heart', 0, 'EXPENSE', now(), now())", category, user.getId());
			this.jdbc.update("INSERT INTO wallet_transactions (id, user_id, type, amount, date, description, "
					+ "category_id, created_at) VALUES (?, ?, 'EXPENSE', 777, '2026-12-05', 'Secret', ?, now())",
					UUID.randomUUID(), user.getId(), category);
			this.jdbc.update("INSERT INTO wallet_recurring (id, user_id, name, type, amount, category_id, description, "
					+ "start_date, next_date, active, created_at, updated_at, repeat_unit, repeat_every) VALUES (?, ?, "
					+ "'Secret', 'EXPENSE', 777, ?, 'Secret', '2026-12-26', '2026-12-26', true, now(), now(), 'WEEK', 1)",
					UUID.randomUUID(), user.getId(), category);
		}
		// The trash: transactions (this range and the one before), a repeat with a late reminder, a balance.
		trash("transactions", expense("50", "2026-12-05", this.food, this.emp));
		trash("transactions", expense("60", "2026-11-05", this.food, this.emp));
		trash("transactions", transaction("INCOME", "50", "2026-12-05", this.salary, this.emp));
		trash("transactions", transaction("INCOME", "60", "2026-11-05", this.salary, this.emp));
		UUID repeat = repeat("Gone", "5", "WEEK", 1, "2026-12-20", null);
		occurrence(repeat, "2026-12-20", "DUE");
		trash("company_recurring", repeat);
		trash("balances", balance("Gone", "100", "2026-12-20", new Cut("x", "1", "DAY", 1, "2026-12-21")));

		for (Client c : List.of(this.b, this.e)) {
			String json = ok(c, "");
			assertThat(json).doesNotContain("Secret").doesNotContain("777").doesNotContain("Gone");
			eq(json, "$.count", 0);
			eq(json, "$.totals.in", "0.00");
			eq(json, "$.totals.out", "0.00");
			eq(json, "$.totals.net", "0.00");
			eq(json, "$.previous.out", "0.00");
			eq(json, "$.months[?(@.out != '0.00' || @.in != '0.00')]", List.of());
			eq(json, "$.categories", List.of());
			eq(json, "$.incomeCount", 0);
			eq(json, "$.previous.in", "0.00");
			eq(json, "$.incomeCategories", List.of());
			eq(json, "$.biggest", List.of());
			eq(json, "$.daily.current.length()", 25);
			eq(json, "$.daily.previous.length()", 30);
			eq(json, "$.daily.current[?(@.out != '0.00' || @.in != '0.00')]", List.of());
			eq(json, "$.daily.previous[?(@.out != '0.00' || @.in != '0.00')]", List.of());
			eq(json, "$.coming.newMoney", "0.00");
			eq(json, "$.coming.fromBalances", "0.00");
			eq(json, "$.coming.items", List.of());
		}
		eq(ok(this.b, ""), "$.members", List.of());
	}

	// ---- coming ----

	@Test
	void everyDateOfARepeatInTheWindow() {
		repeat("Weekly", "10", "WEEK", 1, "2026-12-18", null); // 25 Dec (today), 1 Jan, 8 Jan (last day)
		repeat("Too late", "10", "MONTH", 1, "2027-01-09", null);
		String json = ok(this.e, "");
		eq(json, "$.coming.from", "2026-12-25");
		eq(json, "$.coming.to", "2027-01-08");
		eq(json, "$.coming.items[*].title", List.of("Weekly", "Weekly", "Weekly"));
		eq(json, "$.coming.items[*].date", List.of("2026-12-25", "2027-01-01", "2027-01-08"));
		eq(json, "$.coming.items[0].kind", "REPEAT");
		eq(json, "$.coming.items[0].label", null);
		eq(json, "$.coming.items[0].amount", "10.00");
		eq(json, "$.coming.items[0].logoUrls", List.of());
		eq(json, "$.coming.items[0].icon", "utensils");
		eq(json, "$.coming.newMoney", "30.00");
		eq(json, "$.coming.fromBalances", "0.00");
	}

	@Test
	void paidSkippedPausedEndedAndIncomeRepeatsAreLeftOut() {
		UUID paid = repeat("Paid early", "10", "WEEK", 1, "2026-12-27", null);
		occurrence(paid, "2026-12-27", "DONE");
		UUID waiting = repeat("Waiting", "20", "WEEK", 2, "2026-12-28", null);
		occurrence(waiting, "2026-12-28", "DUE"); // already a reminder: listed once
		UUID skipped = repeat("Skipped", "30", "WEEK", 1, "2026-12-29", null);
		occurrence(skipped, "2026-12-29", "SKIPPED");
		this.jdbc.update("INSERT INTO company_recurring_skips (recurring_id, skip_date, created_by, created_at) "
				+ "VALUES (?, '2027-01-05', ?, now())", skipped, this.emp.getId());
		UUID paused = repeat("Paused", "40", "WEEK", 1, "2026-12-26", null);
		this.jdbc.update("UPDATE company_recurring SET paused = true WHERE id = ?", paused);
		UUID until = repeat("Paused until", "50", "WEEK", 1, "2026-12-30", null);
		this.jdbc.update("UPDATE company_recurring SET paused_until = '2027-01-06' WHERE id = ?", until);
		repeat("Ends", "60", "WEEK", 1, "2026-12-24", "2026-12-31");
		repeat("Ended", "60", "WEEK", 1, "2026-12-04", "2026-12-20");
		UUID income = repeat("Income", "70", "WEEK", 1, "2026-12-26", null);
		this.jdbc.update("UPDATE company_recurring SET type = 'INCOME', category_id = ? WHERE id = ?", this.salary,
				income);

		String json = ok(this.b, "");
		eq(json, "$.coming.items[*].title", List.of("Waiting", "Ends", "Paid early", "Paused until"));
		eq(json, "$.coming.items[*].date", List.of("2026-12-28", "2026-12-31", "2027-01-03", "2027-01-06"));
		eq(json, "$.coming.newMoney", "140.00");
	}

	@Test
	void overdueRemindersComeFirstWithTheirOwnDate() {
		UUID rent = repeat("Rent", "100", "MONTH", 1, "2026-11-20", null);
		occurrence(rent, "2026-11-20", "DUE");
		occurrence(rent, "2026-12-20", "DUE");
		UUID stopped = repeat("Stopped", "7", "WEEK", 1, "2026-12-21", null);
		occurrence(stopped, "2026-12-21", "DUE"); // the reminder stays when the repeat is paused
		this.jdbc.update("UPDATE company_recurring SET paused = true WHERE id = ?", stopped);
		repeat("Soon", "1", "MONTH", 1, "2026-12-25", null);

		String json = ok(this.b, "");
		eq(json, "$.coming.items[*].title", List.of("Rent", "Rent", "Stopped", "Soon"));
		eq(json, "$.coming.items[*].date", List.of("2026-11-20", "2026-12-20", "2026-12-21", "2026-12-25"));
		eq(json, "$.coming.newMoney", "208.00");
	}

	@Test
	void everyCutOfABalanceUntilItIsEmpty() {
		// Daily 1.00 from 21 Dec and 4.00 on 27 Dec; 10.50 at the end of 20 Dec: 6.50 left at the end of 24 Dec.
		UUID id = balance("Twilio", "10.50", "2026-12-20", new Cut("SMS", "1", "DAY", 1, "2026-12-21"),
				new Cut(null, "4", "MONTH", 1, "2026-12-27"));
		String json = ok(this.e, "");
		// 25: 5.50, 26: 4.50, 27: 3.50 then only 3.50 of the 4.00 is left. Then empty.
		eq(json, "$.coming.items[*].date", List.of("2026-12-25", "2026-12-26", "2026-12-27", "2026-12-27"));
		eq(json, "$.coming.items[*].amount", List.of("1.00", "1.00", "1.00", "3.50"));
		eq(json, "$.coming.items[0].kind", "BALANCE_CUT");
		eq(json, "$.coming.items[0].id", id.toString());
		eq(json, "$.coming.items[0].title", "Twilio");
		eq(json, "$.coming.items[0].label", "SMS");
		eq(json, "$.coming.items[3].label", null);
		eq(json, "$.coming.items[0].icon", "utensils");
		eq(json, "$.coming.fromBalances", "6.50");
		eq(json, "$.coming.newMoney", "0.00");
	}

	@Test
	void cutsOnTheEdgesOfTheWindow() {
		balance("Daily", "1000", "2026-12-20", new Cut(null, "2", "DAY", 1, "2026-12-21")); // 15 days
		balance("Last day", "1000", "2026-12-20", new Cut(null, "3", "MONTH", 1, "2027-01-08"));
		balance("Day after", "1000", "2026-12-20", new Cut(null, "3", "MONTH", 1, "2027-01-09"));
		// Recharged today: the amount is the one at the end of today, so today's cut is already in it.
		balance("New", "1000", "2026-12-25", new Cut(null, "5", "WEEK", 2, "2026-12-25"));
		balance("Empty", "0", "2026-12-20", new Cut(null, "5", "DAY", 1, "2026-12-21"));
		repeat("Rent", "100", "MONTH", 1, "2027-01-08", null);
		String json = ok(this.b, "");
		eq(json, "$.coming.items.length()", 18);
		eq(json, "$.coming.items[0].date", "2026-12-25");
		eq(json, "$.coming.items[17].date", "2027-01-08");
		// Same day: the repeat first, then the cuts by name.
		eq(json, "$.coming.items[-4:].title", List.of("Rent", "Daily", "Last day", "New"));
		eq(json, "$.coming.fromBalances", "38.00");
		eq(json, "$.coming.newMoney", "100.00");
	}

	// ---- access and parameters ----

	@Test
	void badParameters() {
		for (String query : List.of("?period=WEEK", "?period=month", "?date=2026-02-30", "?date=25/12/2026",
				"?date=2027-01-01", "?period=YEAR&date=2027-01-01", "?period=QUARTER&date=2027-03-01",
				"?date=0001-01-01", "?date=-999999999-01-01", "?date=%2B999999999-12-31", "?from=2026-12-01",
				"?to=2026-12-01", "?from=2026-12-02&to=2026-12-01", "?from=2026-12-01&to=2026-12-26",
				"?from=2026-02-30&to=2026-12-01", "?from=0001-01-01&to=2026-12-01")) {
			MvcTestResult result = this.b.get(URL + query);
			assertThat(result).as(query).hasStatus(HttpStatus.BAD_REQUEST);
			assertThat(result).bodyJson().extractingPath("$.error").isEqualTo("validation_error");
		}
	}

	@Test
	void needsALogin() {
		assertThat(client().get(URL)).hasStatus(HttpStatus.UNAUTHORIZED);
	}

	// ---- helpers ----

	private void today(String date) {
		this.clock.now = LocalDate.parse(date).atTime(LocalTime.NOON).atZone(MOROCCO).toInstant();
	}

	private String ok(Client client, String query) {
		MvcTestResult result = client.get(URL + query);
		assertThat(result).hasStatusOk();
		return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
	}

	private static void eq(String json, String path, Object expected) {
		Object actual = JsonPath.read(json, path);
		assertThat(actual).as(path).isEqualTo(expected);
	}

	private UUID expense(String amount, String date, UUID category, User by) {
		return transaction("EXPENSE", amount, date, category, by);
	}

	private void income(String amount, String date) {
		transaction("INCOME", amount, date, this.salary, this.boss);
	}

	private UUID transaction(String type, String amount, String date, UUID category, User by) {
		UUID id = UUID.randomUUID();
		this.jdbc.update("INSERT INTO transactions (id, type, amount, date, description, category_id, created_by, "
				+ "created_at) VALUES (?, ?, ?::numeric, ?::date, 'Test', ?, ?, now())", id, type, amount, date, category,
				by.getId());
		return id;
	}

	private void trash(String table, UUID id) {
		this.jdbc.update("UPDATE " + table + " SET deleted_at = now(), deleted_by = ? WHERE id = ?", this.boss.getId(),
				id);
	}

	private UUID subcategory(String name, UUID parent) {
		UUID id = UUID.randomUUID();
		this.jdbc.update("INSERT INTO categories (id, parent_id, name, icon, archived, position, kind, created_at, "
				+ "updated_at) VALUES (?, ?, ?, 'utensils', false, 0, 'EXPENSE', now(), now())", id, parent, name);
		return id;
	}

	private UUID repeat(String name, String amount, String unit, int every, String start, String end) {
		UUID id = UUID.randomUUID();
		this.jdbc.update("INSERT INTO company_recurring (id, type, amount, description, category_id, repeat_unit, "
				+ "repeat_every, start_date, end_date, next_date, paused, created_by, created_at, updated_at) VALUES (?, "
				+ "'EXPENSE', ?::numeric, ?, ?, ?, ?, ?::date, ?::date, ?::date, false, ?, now(), now())", id, amount,
				name, this.food, unit, every, start, end, start, this.emp.getId());
		return id;
	}

	private void occurrence(UUID repeat, String date, String status) {
		this.jdbc.update("INSERT INTO company_recurring_occurrences (id, recurring_id, due_date, status, created_at) "
				+ "VALUES (?, ?, ?::date, ?, now())", UUID.randomUUID(), repeat, date, status);
	}

	private record Cut(String label, String amount, String unit, int every, String first) {
	}

	private UUID balance(String name, String amount, String startDate, Cut... cuts) {
		UUID id = UUID.randomUUID();
		this.jdbc.update("INSERT INTO balances (id, name, category_id, start_amount, start_date, created_by, created_at, "
				+ "updated_at) VALUES (?, ?, ?, ?::numeric, ?::date, ?, now(), now())", id, name, this.food, amount,
				startDate, this.emp.getId());
		for (int i = 0; i < cuts.length; i++) {
			Cut cut = cuts[i];
			this.jdbc.update("INSERT INTO balance_cuts (id, balance_id, position, label, amount, repeat_unit, "
					+ "repeat_every, anchor_date) VALUES (?, ?, ?, ?, ?::numeric, ?, ?, ?::date)", UUID.randomUUID(), id,
					i, cut.label(), cut.amount(), cut.unit(), cut.every(), cut.first());
		}
		return id;
	}

	/** A clock that shows what the test sets. */
	static final class SettableClock extends Clock {

		private volatile Instant now = Instant.parse("2026-12-25T11:00:00Z");

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return Clock.fixed(this.now, zone);
		}

		@Override
		public Instant instant() {
			return this.now;
		}

	}

	@TestConfiguration(proxyBeanMethods = false)
	static class StoppedClock {

		@Bean
		@Primary
		SettableClock settableClock() {
			return new SettableClock();
		}

	}

}
