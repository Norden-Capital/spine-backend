package com.nordencapital.spine.report;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nordencapital.spine.auth.AuthUser;
import com.nordencapital.spine.common.ApiError;

@Tag(name = "Reports", description = "Company numbers, read only. Everyone in the company. Private wallets are never "
		+ "included; things in the trash never count.")
@RestController
public class DashboardController {

	private final DashboardService service;

	public DashboardController(DashboardService service) {
		this.service = service;
	}

	@Operation(summary = "The company dashboard",
			description = "Totals, comparison, 12 months, days, categories, the 5 biggest expenses, people and what is coming "
					+ "in the next 14 days. The current period is compared with the same number of days of the period "
					+ "before; a finished one with the whole period before. With from and to: exactly these days, "
					+ "compared with the same number of days just before (period and date are then not used).")
	@ApiResponse(responseCode = "200", description = "OK")
	@ApiResponse(responseCode = "400", description = "validation_error (bad period or date, the period has not started, or a bad range)",
			content = @Content(schema = @Schema(implementation = ApiError.class)))
	@ApiResponse(responseCode = "401", description = "unauthorized",
			content = @Content(schema = @Schema(implementation = ApiError.class)))
	@GetMapping("/api/reports/dashboard")
	public DashboardResponse dashboard(@AuthenticationPrincipal AuthUser actor,
			@Parameter(description = "Default MONTH", schema = @Schema(allowableValues = { "MONTH", "QUARTER", "YEAR" }))
			@RequestParam(required = false) String period,
			@Parameter(description = "Any day of the period, YYYY-MM-DD (default today, Morocco time)") @RequestParam(
					required = false) String date,
			@Parameter(description = "First day of a free range, YYYY-MM-DD. Needs to") @RequestParam(
					required = false) String from,
			@Parameter(description = "Last day of a free range (included), YYYY-MM-DD, not after today. Needs from") @RequestParam(
					required = false) String to) {
		return this.service.dashboard(actor, period, date, from, to);
	}

}
