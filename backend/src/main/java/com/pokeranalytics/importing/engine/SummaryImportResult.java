package com.pokeranalytics.importing.engine;

/**
 * Outcome of importing one tournament-summary file ({@link HandImportService#importTournamentSummaries})
 * — the summary-document counterpart of {@link ImportResult}.
 *
 * @param summariesImported  summary entries written (or re-written) to {@code tournament_results}
 *                           — one per entry, so a re-entered tournament counts once per entry
 * @param summariesFailed    entries that couldn't be persisted (no tournament id, or the insert
 *                           threw) — counted, not silently dropped
 * @param unparsedLineCount  total {@code TournamentSummary.unparsedLines} across the file
 */
public record SummaryImportResult(int summariesImported, int summariesFailed, int unparsedLineCount) {

    public String status() {
        if (summariesFailed > 0 && summariesImported == 0) {
            return "failed";
        }
        return summariesFailed > 0 ? "partial" : "success";
    }
}
