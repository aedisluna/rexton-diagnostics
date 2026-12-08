"""Install an APK and check DTC continuity in Rexton_API36 using synthetic ECU data only.
Requires the isolated emulator to be running; it never connects to a physical OBD adapter.
"""
import sys,time,json,argparse
from pathlib import Path
import android_test_ui as u
sys.stdout.reconfigure(encoding="utf-8")

def main():
 a=argparse.ArgumentParser();a.add_argument("--apk",required=True);a.add_argument("--label",required=True);a.add_argument("--scenario",default="moving");a.add_argument("--expected",default="VERIFIED_EMPTY");a.add_argument("--verify-pause",action="store_true");a.add_argument("--powertrain",action="store_true");a.add_argument("--out",default=str(u.ROOT/"dist/ui-dtc-flow"));args=a.parse_args()
 u.OUT=Path(args.out);u.OUT.mkdir(parents=True,exist_ok=True)
 u.owned()
 if not (u.OUT/"initial-settings.json").exists():
  initial={k:u.adb("shell","settings","get",ns,k).decode().strip() for ns,k in [("system","screen_off_timeout"),("global","stay_on_while_plugged_in"),("system","font_scale")]}
  (u.OUT/"initial-settings.json").write_text(json.dumps(initial,indent=2),encoding="utf-8")
 u.adb("install","-r",str(Path(args.apk).resolve()),timeout=90)
 for perm in ["android.permission.BLUETOOTH_CONNECT","android.permission.POST_NOTIFICATIONS"]:u.adb("shell","pm","grant","dev.rexton.diagnostics",perm)
 u.adb("shell","input","keyevent","KEYCODE_WAKEUP");u.adb("shell","wm","dismiss-keyguard");u.adb("shell","am","start","-n","dev.rexton.diagnostics/dev.rexton.app.MainActivity");time.sleep(.6)
 u.tab("Связь");u.find_scroll("Без автомобиля");u.tap("Без автомобиля")
 scenario="K-line: ненулевые обороты и скорость, очистка DTC" if args.scenario=="moving" else "K-line: стандартный OBD недоступен, фирменные блоки отвечают"
 u.find_scroll(scenario);u.tap(scenario);u.find_scroll("Запустить симулятор")
 before=set(u.adb("shell","run-as","dev.rexton.diagnostics","ls","files/sessions").decode().splitlines());u.tap("Запустить симулятор");time.sleep(2)
 u.tab("Ошибки");u.tap("Обновить DTC");time.sleep(2);u.capture(args.label+"-read")
 u.tap("Стереть…")
 if args.powertrain:
  u.tap("Дополнительная очистка Powertrain")
 u.capture(args.label+"-confirm");u.tap("Стереть");time.sleep(3);u.capture(args.label+"-result")
 files=set(u.adb("shell","run-as","dev.rexton.diagnostics","ls","files/sessions").decode().splitlines())-before
 by_file={f:[json.loads(l) for l in u.adb("exec-out","run-as","dev.rexton.diagnostics","cat","files/sessions/"+f).decode().splitlines() if l.strip()] for f in files}
 events=sorted([e for ev in by_file.values() for e in ev],key=lambda e:e.get("timestamp",""));tx=[e.get("raw_text","").strip() for e in events if e.get("type")=="wire" and e.get("direction")=="TX"];clear=[e for e in events if e.get("type")=="dtc_clear_result"]
 assert clear and clear[-1]["status"]==args.expected,"Unexpected clear result"
 end=clear[-1]["timestamp"];reads=[e for e in events if e.get("type")=="dtc_result" and e.get("timestamp","")<end];read_end=reads[0]["timestamp"]
 result=dict(label=args.label,data_source="synthetic",session_files=len(files),atfi_count=tx.count("ATFI"),clear_tx_count=tx.count("14FF00"),clear_status=clear[-1]["status"],cycles_after_read=sum(e.get("type")=="kwp_poll_cycle" and read_end<e.get("timestamp","")<end for e in events),cycles_after_clear=sum(e.get("type")=="kwp_poll_cycle" and e.get("timestamp","")>end for e in events),session_end_before_disconnect=sum(e.get("type")=="session_end" for e in events))
 checks={"same_recording":result["session_files"]==1,"no_extra_fast_init":result["atfi_count"]==1,"resume_after_read":result["cycles_after_read"]>0,"resume_after_clear":result["cycles_after_clear"]>0,"clear_once":result["clear_tx_count"]==1,"recording_open":result["session_end_before_disconnect"]==0}
 if args.powertrain:
  start=tx.index("14FF00")
  groups=[e for e in events if e.get("type")=="dtc_clear_group_result"]
  result["clear_commands"]=tx[start:start+3]
  result["group_statuses"]=[(e["command"],e["status"]) for e in groups]
  checks["powertrain_once_with_readback"]=tx.count("140000")==1 and result["clear_commands"]==["14FF00","140000","1802FF00"]
  checks["both_groups_acknowledged"]=result["group_statuses"]==[("14FF00","ACKNOWLEDGED"),("140000","ACKNOWLEDGED")]
 else:
  checks["powertrain_omitted"]=tx.count("140000")==0
 if args.verify_pause:
  u.tab("Панель");u.tap("Пауза");time.sleep(.5)
  sid=next(iter(files))
  def current_events():return [json.loads(l) for l in u.adb("exec-out","run-as","dev.rexton.diagnostics","cat","files/sessions/"+sid).decode().splitlines() if l.strip()]
  old=current_events();old_cycles=sum(e.get("type")=="kwp_poll_cycle" for e in old);old_starts=sum(e.get("type")=="kwp_poll_start" for e in old)
  u.tab("Ошибки");u.tap("Обновить DTC");time.sleep(1);u.tab("Панель");u.capture(args.label+"-paused-read")
  latest=current_events();checks["manual_pause_preserved"]=any(t=="Опрос на паузе" for t,b in u.texts()) and sum(e.get("type")=="kwp_poll_cycle" for e in latest)==old_cycles and sum(e.get("type")=="kwp_poll_start" for e in latest)==old_starts
  checks["paused_read_same_file"]=(set(u.adb("shell","run-as","dev.rexton.diagnostics","ls","files/sessions").decode().splitlines())-before)==files
  result["manual_pause_checked"]=True
 result["checks"]=checks;(u.OUT/(args.label+"-evidence.json")).write_text(json.dumps(result,indent=2),encoding="utf-8");print(json.dumps(result),flush=True)
 assert all(checks.values()),"DTC regression: "+", ".join(k for k,v in checks.items() if not v)

if __name__=="__main__":
 main()
