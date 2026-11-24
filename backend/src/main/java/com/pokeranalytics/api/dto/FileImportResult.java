package com.pokeranalytics.api.dto;

/**
 * One imported file's outcome, mirroring {@code com.pokeranalytics.importing.engine.ImportResult}
 * for a hand-history file, or {@code SummaryImportResult} for a Winamax tournament-summary file.
 *
 * @param summariesImported tournament-summary entries written to {@code tournament_results} — always
 *                          0 for a hand-history file; for a summary file the {@code hands*} counts
 *                          are all 0 and this carries the result instead, with {@code status}
 *                          reporting any entry that failed (docs/10-api-design.md)
 */
public record FileImportResult(
        String filePath, int handsImported, int handsSkipped, int handsFailed,
        int unparsedLineCount, String status, int summariesImported) {
}
