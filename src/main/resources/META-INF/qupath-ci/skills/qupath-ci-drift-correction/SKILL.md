---
name: qupath-ci-drift-correction
description: Estimate XY or XYZ drift and align all channels of a time series using a shared translation.
---

# CI Drift Correction

Choose a stable channel. Ask which one to use if real motion dominates the sample. Translation cannot separate collective cell motion from stage drift without a stationary reference. Use the same channel order throughout a batch.

Use DRIFT_CORRECTION (IMAGES → IMAGES) before segmentation or tracking. It needs at least two time points. XYZ needs at least two Z planes per frame. Align before projecting Z for XYZ. A single input produces one float32 OME-Zarr with all channels, all Z planes and all frames. The adjacent CSV contains observed displacement and the opposite image correction relative to the first frame. Review low correlation and peaks at the search limit. Borders are zero filled. Original annotations and detections do not move. Segment the corrected images again.

Settings use one-based channel numbers. The XY and Z limits are in native pixels and planes per comparison. Use FIRST or PREVIOUS, MEAN or MAX and XY or XYZ. The default is

~~~json
{"mode":"XY","referenceChannel":1,"reference":"FIRST","projection":"MEAN","maxShiftXY":40,"maxShiftZ":5,"subpixel":true,"keepOutputInProject":false}
~~~

Do not enable retention unless requested. No Python, GPU, external service, trained model or network access is required.

[Extension guide](https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/extensions.html#drift-correction) · [Workflow guide](https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-drift-correction)
