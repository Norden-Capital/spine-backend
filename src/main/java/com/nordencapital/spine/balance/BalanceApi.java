package com.nordencapital.spine.balance;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import com.nordencapital.spine.common.Names;
import com.nordencapital.spine.common.Websites;
import com.nordencapital.spine.transaction.TransactionResponse.CategoryRef;
import com.nordencapital.spine.transaction.TransactionResponse.UserRef;

/** The JSON of /api/balances (everyone) and /api/admin/balances (OWNER aliases, trash). */
public final class BalanceApi {

	private BalanceApi() {
	}

	/**
	 * One balance with Spine's guess for today (Morocco day).
	 * @param cuts its cuts (1 to 10), soonest next cut first
	 * @param nextCut the soonest next cut date after today, over all the cuts
	 * @param nextCutAmount the money taken on that date (all the cuts of that day)
	 * @param biggestCut the biggest cut amount (the low limit is at least this)
	 * @param startAmount the start point: balance at the end of startDate (last create, recharge or fix)
	 * @param guess the guessed balance today, never below 0
	 * @param percent guess / startAmount, 0 to 100 (for the bar)
	 * @param perMonth cost a month: every cut's cost a month, added up
	 * @param emptyDate the cut date that takes the guess to $0 (in the past or today when empty); null = too far
	 * @param daysLeft days from today to emptyDate (0 or less when empty), null with emptyDate null
	 * @param lowFrom the first date the guess is under lowLimit (null without a limit)
	 * @param remindDays the reminders: days before empty, biggest first (e.g. [7, 3, 1]); empty = none
	 * @param urgency RED (empty or under the limit), AMBER (empty within the biggest remind day, or the next
	 * cut date goes under the limit), GREEN
	 * @param canEdit true for everyone active in the company (owner and members)
	 * @param deletedAt when it was moved to the trash; null = not in the trash (only the OWNER sees trashed ones)
	 * @param deletedBy who moved it to the trash; null = not in the trash
	 */
	public record Balance(UUID id, String name, String website, List<String> logoUrls, CategoryRef category,
			List<Cut> cuts, LocalDate nextCut, String nextCutAmount, String biggestCut, String lowLimit,
			@ArraySchema(arraySchema = @Schema(description = "Reminder days before empty, biggest first; "
					+ "empty = no reminders"), schema = @Schema(example = "7")) List<Integer> remindDays,
			String note,
			String startAmount, LocalDate startDate, String guess, int percent, String perMonth, LocalDate emptyDate,
			Long daysLeft, boolean empty, LocalDate lowFrom, String urgency, UserRef createdBy, Instant createdAt,
			UserRef updatedBy, Instant updatedAt, boolean canEdit, Instant deletedAt, UserRef deletedBy) {
	}

	/**
	 * One cut of a balance: money a service takes on its own schedule.
	 * @param label optional, e.g. "Cloud VPS 4 MP + Location"
	 * @param unit DAY, WEEK, MONTH, YEAR (every N) or TIMES_A_MONTH (N times a month)
	 * @param nextCut this cut's next date after today
	 */
	public record Cut(UUID id, @Schema(nullable = true) String label, String amount, String unit, int every,
			LocalDate nextCut) {
	}

	/**
	 * @param perMonth all balances' cost a month
	 * @param needRecharge how many are RED or AMBER
	 */
	public record Summary(int count, String perMonth, int needRecharge, int red, int amber) {
	}

	/** @param items most urgent first */
	public record BalanceList(Summary summary, List<Balance> items) {
	}

	/** @param history newest first */
	public record BalanceDetail(Balance balance, List<HistoryItem> history) {
	}

	/**
	 * A history line. CREATED / RECHARGE / FIX: amount (start amount, money added, real balance typed),
	 * guessBefore (RECHARGE, FIX), startAfter, by; RECHARGE also transactionId (the expense). CUTS: the cuts
	 * Spine guessed between two events (or up to today), one line per cut: count, from / to (first and
	 * last cut date), each, total (never more than what was left), cutId and label (the cut's label, may be
	 * null). DELETED / RESTORED (moved to / out of the trash): by,
	 * guessBefore (the guess then); no amount, no startAfter (not a start point).
	 * @param type CREATED, RECHARGE, FIX, DELETED, RESTORED or CUTS
	 * @param date the event date (CUTS: the last cut date)
	 */
	public record HistoryItem(String type, LocalDate date, String amount, String guessBefore, String startAfter,
			UUID transactionId, UserRef by, Long count, LocalDate from, LocalDate to, String each, String total,
			UUID cutId, String label) {
	}

	/** Body of POST and PUT /api/balances. Text is trimmed. */
	public record BalanceRequest(
			@NotBlank @Size(max = 60) @Pattern(regexp = Names.NO_CONTROL_CHARS,
					message = "must not contain control characters") String name,
			@Schema(nullable = true, example = "twilio.com") @Size(max = Websites.MAX_INPUT) String website,
			@Schema(description = "A company EXPENSE category") @NotNull UUID categoryId,
			@Schema(description = "The cuts, 1 to 10. On edit the list replaces the cuts: send the id of a cut "
					+ "you keep (its series is kept), no id for a new one.") @NotNull @Size(min = 1, max = 10)
			List<@NotNull @Valid CutRequest> cuts,
			@Schema(nullable = true, description = "Create only (required): the first top-up, more than 0. It "
					+ "becomes a company expense \"<name> recharge\". Ignored on edit: use fix.") String startAmount,
			@Schema(nullable = true, description = "Optional low limit, at least the biggest cut") String lowLimit,
			@ArraySchema(arraySchema = @Schema(nullable = true, description = "Reminders: one alert this many "
					+ "days before empty. 0 to 5 days, each 1 to 365, no duplicates. Null or missing = [7, 3, 1]; "
					+ "[] = no reminders."), maxItems = 5, uniqueItems = true,
					schema = @Schema(minimum = "1", maximum = "365", example = "7")) List<Integer> remindDays,
			@Schema(nullable = true) @Size(max = 500) String note,
			@Schema(nullable = true, description = "Create only (REQUIRED): 1 to 5 proof files you just uploaded, "
					+ "for the first top-up expense. Ignored on edit.") List<UUID> fileIds,
			@Schema(nullable = true, description = "Create only: the first top-up date, YYYY-MM-DD, not in the "
					+ "future. Empty = today. Ignored on edit.") @Pattern(regexp = "[0-9]{4}-[0-9]{2}-[0-9]{2}",
							message = "must be like 2026-03-31") String date) {

		public BalanceRequest {
			name = (name != null) ? name.strip() : null;
		}

	}

	/** One cut in {@link BalanceRequest}. Text is trimmed. */
	public record CutRequest(
			@Schema(nullable = true, description = "Edit: the id of the cut you keep. Empty = a new cut.") UUID id,
			@Schema(nullable = true, description = "Optional, max 60 characters", example = "Cloud VPS 4 MP + Location")
			@Size(max = 60) @Pattern(regexp = Names.NO_CONTROL_CHARS, message = "must not contain control characters")
			String label,
			@Schema(description = "Money taken each time, more than 0, e.g. \"10.90\"") @NotNull String amount,
			@NotNull @Pattern(regexp = "DAY|WEEK|MONTH|YEAR|TIMES_A_MONTH",
					message = "must be DAY, WEEK, MONTH, YEAR or TIMES_A_MONTH")
			@Schema(allowableValues = { "DAY", "WEEK", "MONTH", "YEAR", "TIMES_A_MONTH" }) String unit,
			@Schema(description = "Every N units (DAY 1-365, WEEK 1-52, MONTH 1-24, YEAR 1-5) or N times a month "
					+ "(1-31)", example = "1") @NotNull Integer every,
			@Schema(nullable = true, description = "The next cut date, after today. Empty = one step after today "
					+ "(edit, same id and how often: the series is kept)") @Pattern(regexp = "[0-9]{4}-[0-9]{2}-[0-9]{2}",
							message = "must be like 2026-03-31") String nextCut) {

		public CutRequest {
			label = (label != null && !label.isBlank()) ? label.strip() : null;
		}

	}

	/** Body of POST /api/balances/{id}/recharge. */
	public record RechargeRequest(
			@Schema(description = "Money added, e.g. \"50.00\"") @NotNull String amount,
			@Schema(description = "YYYY-MM-DD, not in the future, not before the last recharge or fix") @NotNull
			@Pattern(regexp = "[0-9]{4}-[0-9]{2}-[0-9]{2}", message = "must be like 2026-03-31") String date,
			@Schema(description = "REQUIRED: 1 to 5 proof files you just uploaded") List<UUID> fileIds,
			@Schema(nullable = true, description = "Optional note, added as a comment on the expense")
			@Size(max = 500) String note) {
	}

	/** Body of POST /api/balances/{id}/fix. */
	public record FixRequest(@Schema(description = "The real balance now, 0 or more") @NotNull String amount) {
	}

}
