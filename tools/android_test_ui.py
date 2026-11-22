# Native regression helper. Every UI mutation is restricted to the named Rexton emulator.
from pathlib import Path
import subprocess,re,xml.etree.ElementTree as ET
import os,shutil
ROOT=Path(__file__).resolve().parents[1]
_sdk=os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
ADB=os.environ.get("REXTON_TEST_ADB") or (str(Path(_sdk)/"platform-tools"/("adb.exe" if os.name=="nt" else "adb")) if _sdk else shutil.which("adb")) or str(ROOT.parent/"Map/.android-sdk/platform-tools/adb.exe")
SERIAL="emulator-5560"
OUT=ROOT/"dist/ui-dtc-flow"
def adb(*args,timeout=25):
 r=subprocess.run([ADB,"-s",SERIAL,*map(str,args)],capture_output=True,timeout=timeout)
 if r.returncode:raise RuntimeError(r.stderr.decode("utf-8",errors="replace"))
 return r.stdout
def owned():
 assert b"Rexton_API36" in adb("emu","avd","name"),"Only isolated Rexton emulator is allowed"
def layout():
 owned();adb("shell","uiautomator","dump","/data/local/tmp/rexton-ui.xml")
 data=adb("exec-out","cat","/data/local/tmp/rexton-ui.xml")
 return ET.fromstring(data),data
def texts():
 root,_=layout();return [(n.attrib.get("text") or n.attrib.get("content-desc"),n.attrib.get("bounds")) for n in root.iter("node") if n.attrib.get("text") or n.attrib.get("content-desc")]
def rect(node):return list(map(int,re.findall(r"\d+",node.attrib["bounds"])))
def tap(text,contains=False):
 root,_=layout();nodes=[n for n in root.iter("node") if ((text in (n.attrib.get("text","")+n.attrib.get("content-desc",""))) if contains else (text in (n.attrib.get("text"),n.attrib.get("content-desc")))) and n.attrib.get("enabled")=="true"]
 if len(nodes)!=1:raise RuntimeError("Expected one visible control "+text+", got "+str(len(nodes)))
 x1,y1,x2,y2=rect(nodes[0]);assert x2>x1 and y2>y1
 adb("shell","input","tap",(x1+x2)//2,(y1+y2)//2)
def scroll(down=True):
 root,_=layout();scrolls=[n for n in root.iter("node") if n.attrib.get("scrollable")=="true"]
 vertical=[n for n in scrolls if (rect(n)[3]-rect(n)[1])>(rect(n)[2]-rect(n)[0])*.5]
 n=max(vertical,key=lambda n:(rect(n)[3]-rect(n)[1])*(rect(n)[2]-rect(n)[0])) if vertical else root.find("node")
 x1,y1,x2,y2=rect(n);x=(x1+x2)//2;top=y1+int((y2-y1)*.2);bottom=y1+int((y2-y1)*.8)
 adb("shell","input","swipe",x,bottom if down else top,x,top if down else bottom,350)
def find_scroll(text,attempts=9):
 for _ in range(attempts):
  if any(text in t for t,b in texts()):return
  scroll()
 raise RuntimeError("Cannot find "+text)
def capture(name):
 root,data=layout();(OUT/(name+".xml")).write_bytes(data);(OUT/(name+".png")).write_bytes(adb("exec-out","screencap","-p"));return root


def tab(label):
 for attempt in range(5):
  root,_=layout();nodes=[n for n in root.iter("node") if n.get("text")==label and rect(n)[2]-rect(n)[0]>55]
  if nodes:
   tap(label);return
  bars=[n for n in root.iter("node") if n.get("scrollable")=="true" and rect(n)[2]-rect(n)[0]>(rect(n)[3]-rect(n)[1])*3]
  if not bars:raise RuntimeError("No tabs")
  x1,y1,x2,y2=rect(bars[-1]);y=(y1+y2)//2
  left=label in ["Соединение","Панель"]
  adb("shell","input","swipe",x1+70 if left else x2-70,y,x2-70 if left else x1+70,y,300)
 raise RuntimeError("Tab not found "+label)
