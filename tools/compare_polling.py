"""Offline comparison: timed Car Scanner sessions versus Rexton full-pair cycles."""
import argparse
from collections import Counter
from datetime import datetime
import hashlib
import json
from pathlib import Path
import re
import statistics
from build_vehicle_replays import documents, events_from
from analyze_kwp_fields import frame


def car_scanner_sessions(data):
    text=data.decode("utf-8",errors="replace").split("CONTACT DEVELOPER REPORT",1)[0]
    sessions=[]; current=None; command=None; responses=[]; previous_b0=False
    def settle():
        nonlocal command,responses,previous_b0
        if current is not None and command in ("21B01","21B11"):
            valid=[]
            for raw in responses:
                try:
                    block,payload=frame(raw)
                    if command[:4]=="21"+block and len(payload)==(28 if block=="B0" else 45):valid.append(raw)
                except ValueError:pass
            if len(valid)==1:
                current["valid_fast_responses"][command]+=1
                if command=="21B01":previous_b0=True
                else:
                    if previous_b0:current["adjacent_fast_pairs"]+=1
                    previous_b0=False
            else:previous_b0=False
        else:previous_b0=False
        command=None;responses=[]
    def finish():
        settle()
        if current is None or current["end"] is None:return
        seconds=(current["end"]-current["start"]).total_seconds()
        if seconds<=0 or current["adjacent_fast_pairs"]==0:return
        total=sum(current["requests"].values());fast=sum(current["requests"][k] for k in ("21B01","21B11"))
        sessions.append({"duration_seconds":seconds,"adjacent_fast_pairs":current["adjacent_fast_pairs"],
            "average_pair_hz_including_init_and_pauses":current["adjacent_fast_pairs"]/seconds,
            "requests":dict(current["requests"]),"valid_fast_responses":dict(current["valid_fast_responses"]),
            "fast_request_share":fast/total if total else 0})
    for line in re.split(r"\r\n|\r|\n",text):
        start=re.search(r"LOG STARTED:\s*(\d\d\.\d\d\.\d{4} \d\d:\d\d:\d\d)",line)
        end=re.search(r"DISCONNECTED AT:\s*(\d\d\.\d\d\.\d{4} \d\d:\d\d:\d\d)",line)
        if start:
            finish();current={"start":datetime.strptime(start[1],"%d.%m.%Y %H:%M:%S"),"end":None,"requests":Counter(),"valid_fast_responses":Counter(),"adjacent_fast_pairs":0};previous_b0=False
            continue
        if end:
            if current is not None:
                current["end"]=datetime.strptime(end[1],"%d.%m.%Y %H:%M:%S");finish();current=None
            continue
        clean=line.strip().lstrip(">").strip().upper()
        if re.fullmatch(r"(?:[0-9A-F]{2,8}|AT[A-Z0-9]+)",clean):
            settle();command=clean
            if current is not None and clean in ("21B0","21B1","21B01","21B11"):current["requests"][clean]+=1
        elif re.fullmatch(r"(?:[0-9A-F]{2}){7,}",clean):responses.append(clean)
    finish()
    selected=[s for s in sessions if s["duration_seconds"]>=300 and s["fast_request_share"]>=.98 and s["adjacent_fast_pairs"]>=500]
    return {"source_sha256":hashlib.sha256(data).hexdigest(),"sessions":sessions,"long_fast_dominated_sessions":selected,
        "selection_rule":"duration >= 300 s, >= 500 adjacent pairs, >= 98 percent fast requests among B0/B1 reads",
        "limit":"No per-command timestamps. Session averages include initialization, pauses and other operations; not a matched-condition benchmark."}


def rexton_cycles(path):
    runs=[]
    for document in documents(path):
        es=events_from(document)
        start=next((e for e in es if e.get("type")=="session_start"),{})
        if start.get("data_source")!="vehicle":continue
        cycles=[e for e in es if e.get("type")=="kwp_poll_cycle" and e.get("status")=="COMPLETE"]
        if not cycles:continue
        ms=[float(e["cycle_ms"]) for e in cycles]
        if any(x<=0 for x in ms):raise ValueError("invalid cycle duration")
        runs.append({"app_version":start.get("app_version"),"cycles":len(ms),"mean_cycle_ms":statistics.mean(ms),
            "median_cycle_ms":statistics.median(ms),"full_pair_hz":1000/statistics.mean(ms),"polling_modes":sorted({e["polling_mode"] for e in cycles})})
    return {"source_sha256":hashlib.sha256(path.read_bytes()).hexdigest(),"runs":runs}


def main():
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument("carscanner",type=Path);parser.add_argument("rexton",type=Path);parser.add_argument("--output",type=Path)
    args=parser.parse_args();report={"carscanner":car_scanner_sessions(args.carscanner.read_bytes()),"rexton":rexton_cycles(args.rexton)}
    encoded=json.dumps(report,ensure_ascii=False,indent=2)+"\n"
    if args.output:args.output.parent.mkdir(parents=True,exist_ok=True);args.output.write_text(encoded,encoding="utf-8",newline="\n")
    else:print(encoded)


if __name__=="__main__":main()
