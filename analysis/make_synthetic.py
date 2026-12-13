#!/usr/bin/env python3
"""Make fake field data in the exact app CSV format, so the pipeline can be tested before real data exists.

Writes: synthetic/atlas_TEST_*.csv, synthetic/sites.csv, synthetic/predicted.csv
"""
import math
import os

import numpy as np
import pandas as pd

rng = np.random.default_rng(7)
LAT0, LON0 = 23.2120, 72.6840          # any origin near the campus
OUT = "synthetic"
os.makedirs(OUT, exist_ok=True)

HEADER = ("session_id,collector,device,android_sdk,operator,mode,point_id,route_id,env_tag,utc_iso,unix_ms,"
          "lat,lon,alt_m,gps_acc_m,gps_vacc_m,speed_mps,gps_age_ms,data_net_type,override_net_type,source,rat,"
          "registered,pci,arfcn,bands,tac,cell_id,mcc,mnc,rsrp_dbm,rsrq_db,sinr_db,csi_rsrp_dbm,csi_rsrq_db,"
          "csi_sinr_db,rssi_dbm,cqi,timing_advance,cellinfo_age_ms").split(",")

sites = pd.DataFrame({"pci": [101, 102, 103, 201, 202, 203],
                      "sector": ["A1", "A2", "A3", "B1", "B2", "B3"],
                      "x": [0, 0, 0, 450, 450, 450], "y": [0, 0, 0, 300, 300, 300],
                      "height_m": [25] * 6})
sites["lat"] = LAT0 + np.degrees(sites["y"] / 6_371_000)
sites["lon"] = LON0 + np.degrees(sites["x"] / (6_371_000 * math.cos(math.radians(LAT0))))
sites.drop(columns=["x", "y"]).to_csv(f"{OUT}/sites.csv", index=False)


def true_rsrp(x, y, sx, sy, nlos):
    d = math.hypot(x - sx, y - sy) + 10
    return 20 - (32.4 + 20 * math.log10(3.5) + (21 if not nlos else 33) * math.log10(d)) - 12  # arbitrary


rows, preds = [], []
t = 1_765_000_000_000
sid = "TEST_20261214_100000"
for i in range(60):
    x, y = rng.uniform(-100, 550), rng.uniform(-100, 400)
    nlos = rng.random() < 0.5
    env = "NLOS" if nlos else ("TREES" if rng.random() < 0.2 else "LOS")
    pid = f"P{i + 1:02d}"
    cand = [(true_rsrp(x, y, 0, 0, nlos) + rng.normal(0, 5), 101 + int(rng.integers(0, 3))),
            (true_rsrp(x, y, 450, 300, nlos) + rng.normal(0, 5), 201 + int(rng.integers(0, 3)))]
    cand.sort(reverse=True)
    (serv_rsrp, serv_pci), (nb_rsrp, nb_pci) = cand
    # twin prediction = truth + model error + a constant bias (unknown EIRP)
    preds.append({"point_key": f"{sid}/{pid}", "pred_rsrp_dbm": serv_rsrp + rng.normal(0, 6) - 7,
                  "pred_serving_pci": serv_pci if rng.random() < 0.85 else nb_pci})
    for k in range(30):
        t += 1000
        lat = LAT0 + math.degrees((y + rng.normal(0, 2)) / 6_371_000)
        lon = LON0 + math.degrees((x + rng.normal(0, 2)) / (6_371_000 * math.cos(math.radians(LAT0))))
        base = dict.fromkeys(HEADER, "")
        base.update(session_id=sid, collector="TEST", device="Synthetic Phone", android_sdk=34, operator="Jio",
                    mode="point", point_id=pid, env_tag=env, utc_iso=pd.Timestamp(t, unit="ms").isoformat() + "Z",
                    unix_ms=t, lat=f"{lat:.7f}", lon=f"{lon:.7f}", gps_acc_m=round(rng.uniform(3, 8), 1),
                    data_net_type="NR", override_net_type="NONE", gps_age_ms=300)
        for rsrp, pci, reg in [(serv_rsrp, serv_pci, 1), (nb_rsrp, nb_pci, 0)]:
            r = dict(base)
            r.update(source="cellinfo", rat="NR", registered=reg, pci=pci, arfcn=636666, bands=78,
                     rsrp_dbm=int(round(rsrp + rng.normal(0, 2))), sinr_db=int(rng.uniform(0, 25)),
                     rsrq_db=-11, cellinfo_age_ms=400)
            rows.append(r)
# a walk from site A towards site B -> should show a handover from a 10x PCI to a 20x PCI
for k in range(90):
    t += 1000
    x, y = -50 + k * 6, -30 + k * 3.8
    ra, rb = true_rsrp(x, y, 0, 0, False), true_rsrp(x, y, 450, 300, False)
    rsrp, pci = (ra, 102) if ra > rb - 3 else (rb, 201)
    lat = LAT0 + math.degrees(y / 6_371_000)
    lon = LON0 + math.degrees(x / (6_371_000 * math.cos(math.radians(LAT0))))
    r = dict.fromkeys(HEADER, "")
    r.update(session_id=sid, collector="TEST", device="Synthetic Phone", operator="Jio", mode="walk",
             route_id="R01", env_tag="LOS", utc_iso=pd.Timestamp(t, unit="ms").isoformat() + "Z", unix_ms=t,
             lat=f"{lat:.7f}", lon=f"{lon:.7f}", gps_acc_m=5, source="cellinfo", rat="NR", registered=1,
             pci=pci, rsrp_dbm=int(rsrp), sinr_db=10)
    rows.append(r)
pd.DataFrame(rows, columns=HEADER).to_csv(f"{OUT}/atlas_{sid}.csv", index=False)
pd.DataFrame(preds).to_csv(f"{OUT}/predicted.csv", index=False)
print(f"Wrote {len(rows)} rows, {len(preds)} predictions, sites.csv into {OUT}/ (origin {LAT0}, {LON0})")
