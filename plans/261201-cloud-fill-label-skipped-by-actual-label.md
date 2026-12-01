# Cloud 4-hour fill label skipped at 2pm by a nearby actual-curve label

## Symptom (desktop, 2026-12-01 ~14:00)
Cloud cover graph, 11a–3p view. Labels: 99% (start), 94%, 87%, 99% (orange actual, ~1:45p),
66% (end). The forecast curve has no label at 2p, although there is clear space above it.

## Root cause
`CloudFourHourFillLabels.select` skips an hour when any entry in `existingLabelCentersX` lies
within `0.4 * hourWidth` of that hour's x. Both call sites pass the centers of **every** drawn
label:

- Desktop `CloudCoverGraph.kt`: `drawnLabels` = forecast labels + actual-curve labels.
- Android `CloudCoverGraphRenderer.kt`: `drawnLabelBounds` = forecast labels + day labels +
  watermark + actual-curve labels.

The actual-curve "99%" label is centered ~13 px from the 2p point (hour width ~145 px), so 2p
is treated as "already labeled" — but that label shows a different series and value. Its box
does not overlap the 2p candidate box, so collision would not have blocked it.

## Fix
At both call sites, snapshot the forecast percentage-label centers right after the forecast
label pass and pass only those as `existingLabelCentersX`. All drawn boxes remain in
`existingObstacles`, so collision avoidance is unchanged.

No change to the shared selector.

## Tests
- `CloudFourHourFillLabelsTest`: add a case where a non-forecast label sits near an hour but
  is only in `existingObstacles` (not in centers) and does not overlap → hour gets labeled.
- Verify in the desktop app via `./scripts/buildStart-desktop.sh` and a screenshot.
