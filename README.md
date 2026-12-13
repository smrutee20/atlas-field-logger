# ATLAS Field Logger

A small Android app that records real 5G NR and LTE signal measurements with GPS on campus, plus
scripts that compare those measurements with the ATLAS digital twin.

```
android-app/            Android app (Java, no third-party libraries, Android 10+)
analysis/atlas_compare.py   field CSVs -> measured points -> comparison with twin predictions
analysis/make_synthetic.py  fake data in the exact app format, to test the pipeline today
.github/workflows/build-apk.yml   builds the APK on GitHub automatically
```

> **Android only.** iPhones do not let apps read signal strength. Friends with iPhones can walk
> with an Android user, or record GPS tracks only.

---

## 1. Get the APK

**Option A: GitHub (no Android Studio needed)**
1. Create a new private repo and push this whole folder to it.
2. Open the repo's **Actions** tab → "Build APK" → the run finishes in about 3–5 min.
3. Download the **ATLAS-Field-Logger-apk** artifact (a zip with `app-debug.apk`) and send the APK to
   friends over WhatsApp or Drive.

**Option B: Android Studio**
Open the `android-app` folder in Android Studio → let it sync → Build → Build APK(s). If Studio
asks for a Gradle wrapper, accept its suggestion.

**Install on a phone:** open the APK, allow "Install unknown apps" for WhatsApp, Files or Chrome,
then install. Play Protect may warn that the app is unknown; choose "Install anyway".

---

## 2. Field guide for friends (send them this part)

**Before going out**
- Use an Android phone with a **5G SIM (Jio or Airtel)** and 5G turned on (Settings → SIM → Preferred network = 5G).
- Mobile data ON, Location ON, airplane mode OFF. Battery above 50%.
- Open the app → allow **Precise location** and **Phone** permissions. Type your name.

**Point measurement** (the most important data)
1. Walk to a spot. Wait until the GPS line shows **OK** (better than ±10 m).
2. Pick what you see: *can see the tower*, *building blocks the tower*, *under trees*, *indoor* or *not sure*.
3. Hold the phone at chest height (~1.5 m), screen up, without covering the top edge. Press **Start point**.
4. Stand still for 30 s until the double beep. The point ID goes up by itself (P01 → P02 …).
5. Move **at least 20–30 m** and repeat. Aim for **40–80 points per person**, covering:
   open areas near towers, behind big buildings, under tree cover, campus edges and between buildings.
6. Optional: take a photo at each point and name it with the point ID. This helps later.

**Walk logging** (handover and mobility)
- Type a route name (e.g. `GATE_TO_LIBRARY`) → **Start walk** → walk normally along the road → **Stop walk**.
- Do the same route 2–3 times, and walk it in both directions.

**Send the data**
- Press **Save to Downloads + Share CSV** and send it to the data owner. A copy stays in `Downloads/ATLAS/`.
- Keep the app **open** while logging; the screen stays on by itself. Switching apps may pause GPS.

**Two different days or times of day are better than one long session.**

---

## 3. What the app records

One row per cell per second (serving cell and neighbours), plus a GPS-only row if no signal is read:

| Group | Columns |
|---|---|
| Session | `session_id, collector, device, android_sdk, operator, mode, point_id, route_id, env_tag` |
| Time / GPS | `utc_iso, unix_ms, lat, lon, alt_m, gps_acc_m, gps_vacc_m, speed_mps, gps_age_ms` |
| Network | `data_net_type` (NR/LTE), `override_net_type` (NR_NSA = 5G NSA icon) |
| Cell | `source` (`cellinfo` / `sigstr`), `rat`, `registered` (1 = serving), `pci, arfcn, bands, tac, cell_id, mcc, mnc` |
| Signal | `rsrp_dbm, rsrq_db, sinr_db` (SS-RSRP etc. for NR), `csi_*`, LTE `rssi_dbm, cqi, timing_advance`, `cellinfo_age_ms` |

Notes:
- **Jio** runs 5G **SA** on n78 (3.5 GHz, the twin's band): NR serving cell with PCI appears in `cellinfo` rows.
- **Airtel** runs **NSA**: the NR leg often only appears in `sigstr` rows (RSRP without PCI). The LTE anchor carries the PCI.
- Some phones refresh cell info slowly. `cellinfo_age_ms` shows how old each reading is.

---

## 4. Compare with the twin

```bash
pip install pandas numpy matplotlib

# (optional) test now with fake data
python analysis/make_synthetic.py

# 1) field CSVs -> measured points in twin coordinates
python analysis/atlas_compare.py points --csv "data/*.csv" \
    --origin-lat <scene origin lat> --origin-lon <scene origin lon> --out out/
#  -> out/measured_points.csv  (point_key, x, y, z, nr_rsrp_mean, nr_serving_pci, env_tag, ...)
#  -> out/points_per_cell.csv  (every PCI heard at each point -> per-sector comparison)
#  -> out/walk_samples.csv, out/measured_handovers.csv

# 2) run the twin at those x,y,z -> predicted.csv  (see the Claude Code prompt below)

# 3) compare
python analysis/atlas_compare.py compare --measured out/measured_points.csv --pred predicted.csv \
    --sites sites.csv --origin-lat <...> --origin-lon <...> --out out/
#  -> report.md, table.tex (ready for the paper), scatter.png, error_cdf.png, merged.csv
```

`sites.csv` holds the **real** towers: `pci,sector,lat,lon,height_m`. To build it, take the serving
PCIs from `measured_points.csv`, find the matching towers (look at the poles on campus, use
CellMapper, or ask the estate office), and note each sector's direction (azimuth). For this check,
the twin must use these real sites rather than the three planned ATLAS sites.

The script fits **one constant offset** per model, because the operators' transmit power and
antenna gain are unknown. The reported std / RMSE after the offset is the meaningful error.
The 3GPP TR 38.901 UMi and free-space results show what ray tracing adds.

### Claude Code prompt: produce `predicted.csv` from the twin

```
In this repo (ATLAS 5G campus twin, Sionna RT), add a script validation/predict_at_points.py:
- Input: out/measured_points.csv (columns point_key, x, y, z in scene metres, origin = <lat,lon>,
  x east, y north) and sites.csv (pci, sector, lat, lon, height_m) plus a YAML with each sector's
  azimuth, downtilt, Tx power and antenna pattern (create a template; values TBD).
- Convert the real sites to scene coordinates the same way (equirectangular around the origin),
  build the scene with the existing environment twin, place these real sectors at 3.5 GHz,
  and add one Receiver per point at (x, y, z). First verify that the scene origin and axes match
  this convention and tell me if they don't.
- Use the existing radio-twin code path (same max_depth, diffraction, tree loss) to compute
  received power per sector per point, converted to RSRP (power per resource element for the
  configured bandwidth and SCS; state the formula you use).
- Write predicted.csv: point_key, pred_rsrp_dbm (sector with the same PCI as the measured
  nr_serving_pci, else the strongest), pred_serving_pci (strongest sector), plus one column per
  sector pred_rsrp_<pci>.
- Also add a mode that runs walk_samples.csv along each route and outputs predicted handover
  positions with the twin's handover rule, so they can be compared with measured_handovers.csv
  (report the distance in metres between matching handovers).
Don't change existing results. Run it on analysis/make_synthetic.py output first as a smoke test.
```
