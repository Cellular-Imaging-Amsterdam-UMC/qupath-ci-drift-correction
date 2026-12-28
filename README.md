# CI Drift Correction

Estimate XY or XYZ drift in a QuPath time series, align all channels by the same translation and save the drift table. Run on an open image, a batch of project entries or an Images branch in CI Workflow.

[CI catalog](https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/extensions.html#drift-correction) · [Workflow step](https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-drift-correction) · [Fast4DReg paper](https://pmc.ncbi.nlm.nih.gov/articles/PMC10022679/)

## Install

Use QuPath 0.7.0 or later with its usual OpenCV and OME-Zarr libraries. Install the release JAR in the QuPath extensions directory and restart. Keep one version of the JAR. Registration runs locally on CPU without Python, model weights, a GPU or a network connection. CI Workflow can additionally use the configured Python environment to compact its OME-Zarr outputs.

## Correct a movie

1. Open a movie with at least two time points. Choose **Extensions → CI Drift Correction → Correct Drift…**. For several project entries, save the current image and choose **Run on Project Images…**.
2. Select **XY** for lateral drift. Choose **XYZ** to also estimate axial motion before making a Z projection. XYZ needs at least two Z planes.
3. Choose a stable reference channel. The algorithm cannot distinguish coordinated specimen motion from stage drift without a stationary reference. Review the result on a short representative movie first.
4. Choose **First frame** to measure each frame relative to the initial frame. Choose **Previous frame** to compare consecutive frames and accumulate the shifts. Accumulation can also accumulate estimation errors.
5. Choose **Mean intensity** or **Maximum intensity** for the projections. Set search limits per comparison in pixels for XY and planes for Z. The search also stops at half of each projection dimension. Leave **Subpixel refinement** on for fractional motion.
6. Run correction. The single-image command displays an interactive drift table. Use **CI Tools → Compare** to inspect several time points and check image borders.

The source is unchanged. The output folder contains a new float32 `*_drift.ome.zarr` and an adjacent `*_drift.csv`. Every channel, Z plane and time point is retained. The CSV name and settings are also recorded under `ci_drift` in the Zarr attributes. QuPath calibration and channel information are reused. The metadata merger carries matching optical details from a single OME image, including wavelengths, pinhole and objective information when available. It cannot safely infer which scene to use in an ambiguous multi-image file.

The series is translated onto the original canvas with zero-filled borders. For intensity analysis, restrict measurements to a common valid region. Objects and labels stay with the original input. Segment and track the registered images.

## How registration works

This is an independent implementation based on Pylvänäinen et al., *Fast4DReg – fast registration of 4D microscopy datasets*, Journal of Cell Science (2023), [doi:10.1242/jcs.260728](https://doi.org/10.1242/jcs.260728). Please cite the paper when using this approach.

- The reference channel is projected along Z for XY. In XYZ mode a second pass applies the lateral shift and projects along Y for axial alignment. Shared valid columns prevent a zero-filled edge from dominating the axial correlation.
- The implementation uses OpenCV cross-products, normalized for each candidate's overlap, and a local three-sample quadratic peak fit on each axis for subpixel refinement. The original Fiji macro uses a different transform and peak interpolation. Expect small numerical differences.
- XY registration uses block averages for large fields to bound the longest projection axis at 1024 pixels. Z sampling is unchanged. The projected width and height must each be at least four. A single XZ projection is limited to 4,194,304 samples.
- Only current and reference projections are retained. Output tiles read the required source area, with interpolation across tile boundaries. The inverse mapping uses source position = output position + observed drift, with bilinear XY interpolation and linear Z interpolation. The correction translates the data by the negative of the reported drift.
- An empty or constant reference projection stops the run. Review flags mark an optimum at the search limit or a correlation below 0.25. Flagged corrections remain in the output. Inspect and adjust the reference channel or search range where appropriate.
- The CSV uses one-based frame numbers. X increases to the right, Y increases down and Z increases toward larger plane indices. Time in seconds and displacements in micrometres are blank when the corresponding calibration is unavailable. The first frame has zero shift. XY-only runs leave Z correlation empty.

## CI Workflow and MCP

Use **CI Drift Correction** before segmentation. The input and output ports are both **Images**. The workflow run folder receives the exports. Keep images in project defaults to off. Additional steps receive results even when temporary entries are removed from the project after the run. Settings are serialized with a one-based reference channel. See the [MCP skill](src/main/resources/META-INF/qupath-ci/skills/qupath-ci-drift-correction/SKILL.md) and choose **Open example Groovy script** to run the public Java API from QuPath.

## Build and test

Use JDK 25. On Windows, point Gradle at the local QuPath application when available.

```powershell
.\gradlew.bat jar "-PqupathAppDir=T:\QuPath\QuPath7-StandAlone-Full\QuPath-v0.7.1-Windows\app"
.\tools\Test-Drift.ps1 -Standalone 'T:\QuPath\QuPath7-StandAlone-Full' -Movie 'T:\QuPath\images\CI-Demos\Images\12 C elegans nuclei.ome.tif' -Capture
```

The test uses generated phantoms with known integer and subpixel shifts, two channels, anisotropic calibration, a tile-boundary check and a temporary project. Supply an authorized 3D movie with at least two time points and a stable first channel. The optional dark-theme screen test starts an isolated QuPath profile, opens both dialogs, checks settings persistence and captures their content. The original project and image are unchanged.

## License

GPL-3.0. See [third-party notices](THIRD_PARTY.md) for attribution and runtime requirements.
