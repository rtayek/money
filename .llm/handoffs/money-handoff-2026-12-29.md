# Money project handoff · December 29, 2026

**The code review is finished. No patch is waiting to be applied.** Start with Ray’s next question. If he wants to resume the financial review, the main unresolved question is which Citi dispute credits became permanent.

## Getting started

- Repository: [rtayek/money](https://github.com/rtayek/money). Read `AGENTS.md` and `.llm/working-context.md` first. Read `doc/patterns.md` before changing transaction matching, signs, duplicate handling, or merchant names.
- Ray uses Windows 11, Git Bash, Eclipse and JDK 25. Give short, paste-ready commands from the Money directory. Prefer small changes and no new dependencies. Don’t push unless asked.
- Keep this handoff, bank exports, and generated financial reports private and out of Git. The figures below describe earlier exports, not live balances.
- Run `sh scripts/run-spending-plot.sh` from the repository root. For a missing month, first check the newest date in `all.csv` and whether the partial month is displayed.

## What is settled

- **Plot:** A point on the first represents that entire calendar month. “Surplus / shortfall” means income minus spending. Positive means money left over. Ray applied and reviewed the label change.
- **Checks:** The GitHub default branch now reflects removal of `UncategorizedCheckReport.java` and its documentation entry. The remaining plot code compiled and a sample check report passed. No need to reapply the cleanup patch.
- **Reports:** `SpendingPlot` writes `uncategorized-checks.csv`, `recurring-candidates.csv`, `standard-deviations.csv`, and `duplicate-pairs.csv` under `reports/`. Eligible uncategorized outflows count as spending. Non-check uncategorized expenses print to the console. Positive uncategorized entries generally do not count as income.
- **Social Security:** The bank confirmed both December 3 deposits. Simplifi had moved Laurie’s $1,196 entry to January 3, 2026. Ray corrected the existing entry to December 3 and saw both deposits. Do not add another. If income still looks low, verify the Reports exclusions for October 2, November 3 and December 3 in a fresh export.
- **Amex Gold:** Keep both feeds connected. Ray excluded the overlapping account in Simplifi. Exclusions can leave rows in exports, so check the duplicate report before drawing conclusions. Do not delete transactions based on matching amounts alone.

## Open items, only when Ray wants to resume

1. **Citi disputes.** The December 26 review of `Since Dec 10, 2026.CSV` found 55 investigation credits totaling $1,133.46, plus nine Hypnopixels credits of $179.91 less four reversals of $79.96. Net observed credit: **$1,233.41**. A separate $49.98 Nibble credit and debit canceled. “Cleared” did not establish final resolution. Compare Citi’s written decisions and subsequent reversals against the prior entries. Don’t count the same 55 credits again in overlapping exports.
2. **GoDaddy / PayPal — deferred by Ray.** See `spending-offset-review.md` in the ChatGPT Library. The review flagged 28 possible duplicate purchases totaling $655.35, not confirmed duplicates. For November’s $99.99 items, distinguish PayPal funding transfers from merchant refunds using transaction details. Ray believes his brother may have reversed the purchases. No automatic corrections.
3. **Amex REDIST adjustments.** Four equal-and-opposite pairs netted to zero. Intended treatment: Financial on both sides, excluded from Reports and Spending Plan. Ray planned to exclude all eight entries. Verify before assuming it is done.
4. **Simplifi export.** Ray prefers manual updates. `simplifi-manual-export.zip` is in the Library. Its script, `sh scripts/export-simplifi.sh`, passed synthetic checks but has not been verified against live Simplifi on Windows. No weekly job was set up. Keep Simplifi notes on one line.

## Comparing exports

Preserve the previous `all.csv` and save a fresh All Accounts export as `current-all.csv` before replacing anything. From Git Bash:

```sh
Rscript scripts/simplifi-diff.r all.csv current-all.csv reports/export-review
```

Inspect `reports/export-review/simplifi-changes.csv`. A removal and an addition with the same account, payee and amount can indicate a date change, as happened with the December deposit. Confirm against the bank before changing Simplifi.
