package com.nordencapital.spine.common;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * One company payment that is coming (dashboard).
 * @param kind REPEAT (a repeat expense: new money) or BALANCE_CUT (money taken from a
 * balance, already paid with the top-up)
 * @param id the repeat id or the balance id
 * @param label the cut's label (BALANCE_CUT), or null
 * @param amount money text; the last cut before a balance is empty is only what was left
 * @param icon the category's icon, for when no logo loads
 */
public record ComingItem(String kind, UUID id, String title, String label, LocalDate date, String amount,
		List<String> logoUrls, String icon) {

	public static final String REPEAT = "REPEAT";

	public static final String BALANCE_CUT = "BALANCE_CUT";

}
