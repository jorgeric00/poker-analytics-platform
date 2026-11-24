package com.pokeranalytics.importing.engine;

import java.util.List;

/**
 * Outcome of importing one tournament-summary file ({@link HandImportService#importTournamentSummaries})
 * — the summary-document counterpart of {@link ImportResult}.
 *
 * @param summariesImported  summary entries written (or re-written) to {@code tournament_results}
 *                           — one per entry, so a re-entered tournament counts once per entry
 * @param summariesSkipped   entries of a player who isn't a configured Hero nickname ({@code
 *                           HeroIdentity}) — not stored, since {@code tournament_results} is Hero-only
 * @param summariesFailed    entries that couldn't be persisted (no tournament id, or the insert
 *                           threw) — counted, not silently dropped
 * @param unparsedLineCount  total {@code TournamentSummary.unparsedLines} across the file
 * @param warnings           human-readable reason for every skipped entry, grouped by player
 */
public record SummaryImportResult(int summariesImported, int summariesSkipped, int summariesFailed,
        int unparsedLineCount, List<String> warnings) {

    public String status() {
        if (summariesFailed > 0 && summariesImported == 0) {
            return "failed";
        }
        return (summariesSkipped > 0 || summariesFailed > 0) ? "partial" : "success";
    }
}
