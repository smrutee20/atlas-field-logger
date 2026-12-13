#!/usr/bin/env python3
"""
ATLAS field data -> twin comparison.

Step 1  (points):   field CSVs from the phone app  ->  measured_points.csv, points_per_cell.csv,
                    walk_samples.csv, measured_handovers.csv  (all with local scene x, y)
Step 2  (you):      run the twin at the measured_points.csv positions and write predicted.csv
                    with columns: point_key, pred_rsrp_dbm [, pred_serving_pci]
Step 3  (compare):  measured vs predicted (+ 3GPP TR 38.901 UMi and free-space references)
                    -> report.md, table.tex, scatter.png, error_cdf.png, merged.csv

Usage:
  python atlas_compare.py points  --csv "data/*.csv" --origin-lat 23.2156 --origin-lon 72.6842 --out out/
  python atlas_compare.py compare --measured out/measured_points.csv --pred predicted.csv \
         --sites sites.csv --out out/

sites.csv (optional, for the 38.901 / free-space references and serving-sector naming):
  pci,sector,lat,lon,height_m
"""
import argparse
import glob
import math
import os
import sys

import numpy as np
import pandas as pd

R_EARTH = 6_371_000.0


# ----------------------------------------------------------------------------- helpers

def to_local(lat, lon, lat0, lon0, rot_deg=0.0):
    """lat/lon -> local metres (x east, y north), optionally rotated to match the scene axes."""
    x = np.radians(np.asarray(lon, float) - lon0) * R_EARTH * math.cos(math.radians(lat0))
    y = np.radians(np.asarray(lat, float) - lat0) * R_EARTH
    if rot_deg:
        a = math.radians(rot_deg)
        x, y = x * math.cos(a) - y * math.sin(a), x * math.sin(a) + y * math.cos(a)
    return x, y


def load_field_csvs(pattern):
    files = sorted(set(glob.glob(pattern)))
    if not files:
        sys.exit(f"No CSV files match {pattern!r}")
    dfs = []
    for f in files:
        head = pd.read_csv(f, nrows=0).columns
        if "session_id" not in head or "rsrp_dbm" not in head:
            print(f"  skipping {os.path.basename(f)} (not an ATLAS Field Logger CSV)")
            continue
        d = pd.read_csv(f, dtype={"point_id": str, "route_id": str, "pci": "Int64"})
        d["source_file"] = os.path.basename(f)
        dfs.append(d)
    if not dfs:
        sys.exit("No ATLAS Field Logger CSVs found")
    df = pd.concat(dfs, ignore_index=True)
    num = ["lat", "lon", "gps_acc_m", "rsrp_dbm", "rsrq_db", "sinr_db", "cellinfo_age_ms", "unix_ms", "arfcn"]
    for c in num:
        df[c] = pd.to_numeric(df[c], errors="coerce")
    df["registered"] = pd.to_numeric(df["registered"], errors="coerce")
    print(f"Loaded {len(df)} rows from {len(dfs)} file(s)")
    return df


def primary_rows(df, rat):
    """One serving-cell reading per timestamp: registered cellinfo row, else SignalStrength row."""
    d = df[(df["rat"] == rat) & df["rsrp_dbm"].notna()].copy()
    d["prio"] = np.where((d["source"] == "cellinfo") & (d["registered"] == 1), 0,
                         np.where(d["source"] == "sigstr", 1, 9))
    d = d[d["prio"] < 9].sort_values(["session_id", "unix_ms", "prio"])
    d = d.drop_duplicates(["session_id", "unix_ms"], keep="first")
    # carry the PCI from the registered cellinfo row onto SignalStrength rows of the same instant
    reg = df[(df["rat"] == rat) & (df["source"] == "cellinfo") & (df["registered"] == 1)][
        ["session_id", "unix_ms", "pci"]].drop_duplicates(["session_id", "unix_ms"])
    d = d.drop(columns=["pci"]).merge(reg, on=["session_id", "unix_ms"], how="left")
    return d


def mode_or_na(s):
    s = s.dropna()
    return s.mode().iloc[0] if len(s) else pd.NA


# ----------------------------------------------------------------------------- step 1

def cmd_points(a):
    df = load_field_csvs(a.csv)
    os.makedirs(a.out, exist_ok=True)
    good = df[df["gps_acc_m"].notna() & (df["gps_acc_m"] <= a.max_gps_acc)]
    print(f"Rows with GPS accuracy <= {a.max_gps_acc} m: {len(good)} / {len(df)}")

    # ---------- point measurements
    pts = good[good["mode"] == "point"].copy()
    pts["point_key"] = pts["session_id"].astype(str) + "/" + pts["point_id"].astype(str)
    out_rows, cell_rows = [], []
    for key, g in pts.groupby("point_key"):
        rec = {
            "point_key": key, "collector": g["collector"].iloc[0], "point_id": g["point_id"].iloc[0],
            "env_tag": mode_or_na(g["env_tag"]), "operator": mode_or_na(g["operator"]),
            "device": g["device"].iloc[0],
            "lat": g["lat"].median(), "lon": g["lon"].median(),
            "gps_acc_m": g["gps_acc_m"].median(), "utc_start": g["utc_iso"].min(),
        }
        for rat in ("NR", "LTE"):
            p = primary_rows(g, rat)
            k = rat.lower()
            rec[f"{k}_rsrp_mean"] = p["rsrp_dbm"].mean() if len(p) else np.nan
            rec[f"{k}_rsrp_std"] = p["rsrp_dbm"].std() if len(p) > 1 else np.nan
            rec[f"{k}_sinr_mean"] = p["sinr_db"].mean() if len(p) else np.nan
            rec[f"{k}_n"] = len(p)
            rec[f"{k}_serving_pci"] = mode_or_na(p["pci"]) if len(p) else pd.NA
        out_rows.append(rec)
        # every cell heard (serving + neighbours) -> per-sector comparison
        ci = g[(g["source"] == "cellinfo") & g["rsrp_dbm"].notna() & g["pci"].notna()]
        for (rat, pci), c in ci.groupby(["rat", "pci"]):
            cell_rows.append({"point_key": key, "rat": rat, "pci": int(pci), "arfcn": mode_or_na(c["arfcn"]),
                              "rsrp_mean": c["rsrp_dbm"].mean(), "rsrp_std": c["rsrp_dbm"].std(),
                              "n": len(c), "registered_frac": c["registered"].mean()})
    mp = pd.DataFrame(out_rows)
    if len(mp):
        mp["x"], mp["y"] = to_local(mp["lat"], mp["lon"], a.origin_lat, a.origin_lon, a.rotation_deg)
        mp["z"] = a.ue_height
        mp = mp[mp[["nr_n", "lte_n"]].max(axis=1) >= a.min_samples]
    mp.to_csv(os.path.join(a.out, "measured_points.csv"), index=False)
    pd.DataFrame(cell_rows).to_csv(os.path.join(a.out, "points_per_cell.csv"), index=False)
    print(f"Points kept (>= {a.min_samples} samples): {len(mp)}  -> measured_points.csv")

    # ---------- walks
    w = good[good["mode"] == "walk"]
    walk_parts, ho_rows = [], []
    for (sid, rid), g in w.groupby(["session_id", "route_id"]):
        rat = "NR" if (g["rat"] == "NR").any() else "LTE"
        p = primary_rows(g, rat).sort_values("unix_ms")
        if p.empty:
            continue
        p = p[["session_id", "route_id", "unix_ms", "utc_iso", "lat", "lon", "gps_acc_m",
               "rat", "pci", "rsrp_dbm", "sinr_db", "env_tag"]].copy()
        p["x"], p["y"] = to_local(p["lat"], p["lon"], a.origin_lat, a.origin_lon, a.rotation_deg)
        walk_parts.append(p)
        pc = p.dropna(subset=["pci"])
        prev = None
        for _, r in pc.iterrows():
            if prev is not None and r["pci"] != prev["pci"]:
                ho_rows.append({"session_id": sid, "route_id": rid, "utc_iso": r["utc_iso"], "rat": rat,
                                "from_pci": int(prev["pci"]), "to_pci": int(r["pci"]),
                                "x": r["x"], "y": r["y"], "lat": r["lat"], "lon": r["lon"]})
            prev = r
    ws = pd.concat(walk_parts) if walk_parts else pd.DataFrame()
    ws.to_csv(os.path.join(a.out, "walk_samples.csv"), index=False)
    pd.DataFrame(ho_rows).to_csv(os.path.join(a.out, "measured_handovers.csv"), index=False)
    print(f"Walk samples: {len(ws)}   measured handovers: {len(ho_rows)}")


# ----------------------------------------------------------------------------- references

def pl_umi(d2d, h_bs, h_ut, fc_ghz, los):
    """3GPP TR 38.901 UMi Street Canyon path loss (dB)."""
    d2d = np.maximum(d2d, 10.0)
    d3d = np.sqrt(d2d ** 2 + (h_bs - h_ut) ** 2)
    d_bp = 4 * (h_bs - 1.0) * (h_ut - 1.0) * fc_ghz * 1e9 / 3e8
    pl1 = 32.4 + 21 * np.log10(d3d) + 20 * np.log10(fc_ghz)
    pl2 = (32.4 + 40 * np.log10(d3d) + 20 * np.log10(fc_ghz)
           - 9.5 * np.log10(d_bp ** 2 + (h_bs - h_ut) ** 2))
    pl_los = np.where(d2d <= d_bp, pl1, pl2)
    pl_nlos = np.maximum(pl_los, 35.3 * np.log10(d3d) + 22.4 + 21.3 * np.log10(fc_ghz) - 0.3 * (h_ut - 1.5))
    return np.where(los, pl_los, pl_nlos)


def pl_fspl(d2d, h_bs, h_ut, fc_ghz):
    d3d = np.sqrt(np.maximum(d2d, 1.0) ** 2 + (h_bs - h_ut) ** 2)
    return 32.4 + 20 * np.log10(fc_ghz) + 20 * np.log10(d3d)


def stats(meas, pred, fit_offset=True):
    m = np.asarray(meas, float)
    p = np.asarray(pred, float)
    ok = np.isfinite(m) & np.isfinite(p)
    m, p = m[ok], p[ok]
    if len(m) < 3:
        return None
    raw_bias = float(np.mean(p - m))
    off = float(np.mean(m - p)) if fit_offset else 0.0
    e = p + off - m
    return {"n": len(m), "raw_bias_db": raw_bias, "offset_db": off,
            "mean_err_db": float(e.mean()), "std_db": float(e.std(ddof=1)),
            "rmse_db": float(np.sqrt(np.mean(e ** 2))), "mae_db": float(np.mean(np.abs(e))),
            "pearson_r": float(np.corrcoef(m, p)[0, 1]),
            "spearman_r": float(pd.Series(m).rank().corr(pd.Series(p).rank())),
            "err": e, "meas": m, "pred_cal": p + off}


# ----------------------------------------------------------------------------- step 3

def cmd_compare(a):
    os.makedirs(a.out, exist_ok=True)
    mp = pd.read_csv(a.measured, dtype={"point_key": str})
    pr = pd.read_csv(a.pred, dtype={"point_key": str})
    metric = f"{a.rat.lower()}_rsrp_mean"
    df = mp.merge(pr, on="point_key", how="inner")
    df = df[df[metric].notna() & df["pred_rsrp_dbm"].notna()].copy()
    print(f"Matched points: {len(df)} (measured {len(mp)}, predicted {len(pr)})")
    if len(df) < 3:
        sys.exit("Need at least 3 matched points")

    models = {"Twin (ray-traced)": df["pred_rsrp_dbm"].values}

    if a.sites:
        sites = pd.read_csv(a.sites)
        sites["sx"], sites["sy"] = to_local(sites["lat"], sites["lon"], a.origin_lat, a.origin_lon, a.rotation_deg)
        spci = f"{a.rat.lower()}_serving_pci"
        site_by_pci = sites.set_index("pci")
        d2d, hbs = [], []
        for _, r in df.iterrows():
            pci = r.get(spci)
            if pd.notna(pci) and int(pci) in site_by_pci.index:
                s = site_by_pci.loc[int(pci)]
                if isinstance(s, pd.DataFrame):
                    s = s.iloc[0]
            else:  # unknown PCI: nearest site
                i = np.argmin((sites["sx"] - r["x"]) ** 2 + (sites["sy"] - r["y"]) ** 2)
                s = sites.iloc[i]
            d2d.append(math.hypot(r["x"] - s["sx"], r["y"] - s["sy"]))
            hbs.append(s["height_m"])
        df["dist_m"] = d2d
        d2d, hbs = np.array(d2d), np.array(hbs, float)
        los = (df["env_tag"] == "LOS").values
        models["3GPP TR 38.901 UMi"] = -pl_umi(d2d, hbs, a.ue_height, a.fc_ghz, los)
        models["Free space"] = -pl_fspl(d2d, hbs, a.ue_height, a.fc_ghz)

    results = {}
    for name, pred in models.items():
        results[name] = stats(df[metric].values, pred, fit_offset=not a.no_offset)
        df[f"cal_{name}"] = results[name]["pred_cal"] if results[name] else np.nan

    # per environment tag, twin only
    by_env = {}
    for tag, g in df.groupby("env_tag"):
        s = stats(g[metric].values, g["pred_rsrp_dbm"].values + results["Twin (ray-traced)"]["offset_db"],
                  fit_offset=False)
        if s:
            by_env[tag] = s

    serving_agree = None
    spci = f"{a.rat.lower()}_serving_pci"
    if "pred_serving_pci" in df.columns and spci in df.columns:
        ok = df[spci].notna() & df["pred_serving_pci"].notna()
        if ok.any():
            serving_agree = float((df.loc[ok, spci].astype(int) == df.loc[ok, "pred_serving_pci"].astype(int)).mean())

    df.drop(columns=[c for c in df.columns if c.startswith("cal_")]).to_csv(
        os.path.join(a.out, "merged.csv"), index=False)

    # ---------- report
    keys = ["n", "offset_db", "mean_err_db", "std_db", "rmse_db", "mae_db", "pearson_r", "spearman_r"]
    lines = [f"# Twin vs field measurements ({a.rat} RSRP)\n",
             f"Matched points: {len(df)}. One constant offset fitted per model "
             f"(unknown EIRP / cable / antenna gain){' - DISABLED' if a.no_offset else ''}.\n",
             "| Model | " + " | ".join(keys) + " |", "|" + "---|" * (len(keys) + 1)]
    for name, s in results.items():
        if s:
            lines.append(f"| {name} | " + " | ".join(f"{s[k]:.2f}" if isinstance(s[k], float) else str(s[k]) for k in keys) + " |")
    lines += ["", "## Twin error by environment", "| env_tag | n | mean_err_db | std_db | rmse_db |", "|---|---|---|---|---|"]
    for tag, s in by_env.items():
        lines.append(f"| {tag} | {s['n']} | {s['mean_err_db']:.2f} | {s['std_db']:.2f} | {s['rmse_db']:.2f} |")
    if serving_agree is not None:
        lines += ["", f"**Serving-sector agreement:** {serving_agree * 100:.1f}% of points"]
    open(os.path.join(a.out, "report.md"), "w").write("\n".join(lines) + "\n")

    tex = ["\\begin{table}[t]", "\\centering",
           f"\\caption{{Predicted vs measured {a.rat} RSRP at {len(df)} campus points}}",
           "\\begin{tabular}{lcccc}", "\\hline",
           "Model & Mean err. (dB) & Std (dB) & RMSE (dB) & Pearson $r$ \\\\", "\\hline"]
    for name, s in results.items():
        if s:
            tex.append(f"{name} & {s['mean_err_db']:.1f} & {s['std_db']:.1f} & {s['rmse_db']:.1f} & {s['pearson_r']:.2f} \\\\")
    tex += ["\\hline", "\\end{tabular}", "\\end{table}"]
    open(os.path.join(a.out, "table.tex"), "w").write("\n".join(tex) + "\n")
    print("\n".join(lines))

    # ---------- plots
    try:
        import matplotlib
        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
        colors = ["#2a6fdb", "#e07b39", "#7a7a7a"]
        fig, ax = plt.subplots(figsize=(4.2, 4))
        for (name, s), c in zip(results.items(), colors):
            if s:
                ax.scatter(s["meas"], s["pred_cal"], s=14, alpha=0.75, label=f"{name} (RMSE {s['rmse_db']:.1f} dB)", color=c)
        lo = min(min(s["meas"].min(), s["pred_cal"].min()) for s in results.values() if s) - 3
        hi = max(max(s["meas"].max(), s["pred_cal"].max()) for s in results.values() if s) + 3
        ax.plot([lo, hi], [lo, hi], "k--", lw=1)
        ax.set_xlabel("Measured RSRP (dBm)")
        ax.set_ylabel("Predicted RSRP (dBm, offset-calibrated)")
        ax.legend(fontsize=7, frameon=False)
        fig.tight_layout()
        fig.savefig(os.path.join(a.out, "scatter.png"), dpi=200)
        fig, ax = plt.subplots(figsize=(4.2, 3.2))
        for (name, s), c in zip(results.items(), colors):
            if s:
                e = np.sort(np.abs(s["err"]))
                ax.plot(e, np.arange(1, len(e) + 1) / len(e), label=name, color=c)
        ax.set_xlabel("|Prediction error| (dB)")
        ax.set_ylabel("CDF")
        ax.grid(alpha=0.3)
        ax.legend(fontsize=7, frameon=False)
        fig.tight_layout()
        fig.savefig(os.path.join(a.out, "error_cdf.png"), dpi=200)
        print(f"Plots written to {a.out}")
    except ImportError:
        print("matplotlib not installed - skipping plots")


# ----------------------------------------------------------------------------- main

def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)

    def geo(p):
        p.add_argument("--origin-lat", type=float, required=True, help="latitude of the twin scene origin (0,0)")
        p.add_argument("--origin-lon", type=float, required=True, help="longitude of the twin scene origin (0,0)")
        p.add_argument("--rotation-deg", type=float, default=0.0, help="rotate local axes if the scene is not east/north aligned")
        p.add_argument("--ue-height", type=float, default=1.5)
        p.add_argument("--out", default="out")

    p = sub.add_parser("points", help="field CSVs -> measured points / walks")
    p.add_argument("--csv", required=True, help='glob, e.g. "data/*.csv"')
    p.add_argument("--max-gps-acc", type=float, default=10.0)
    p.add_argument("--min-samples", type=int, default=10)
    geo(p)
    p.set_defaults(func=cmd_points)

    c = sub.add_parser("compare", help="measured vs twin predictions")
    c.add_argument("--measured", required=True)
    c.add_argument("--pred", required=True, help="CSV: point_key, pred_rsrp_dbm [, pred_serving_pci]")
    c.add_argument("--sites", help="CSV: pci, sector, lat, lon, height_m (enables 38.901 / FSPL references)")
    c.add_argument("--rat", default="NR", choices=["NR", "LTE"])
    c.add_argument("--fc-ghz", type=float, default=3.5)
    c.add_argument("--no-offset", action="store_true", help="do not fit a constant offset")
    geo(c)
    c.set_defaults(func=cmd_compare)

    a = ap.parse_args()
    a.func(a)


if __name__ == "__main__":
    main()
