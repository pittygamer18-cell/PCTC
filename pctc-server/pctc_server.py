#!/usr/bin/env python3
"""
PCTC Server: the small companion that lets the PCTC launcher watch a PC.

Run it on any PC you want in PCTC's Servers tab. The phone then sees:
  • live CPU, RAM, drive and temperature readings, uptime and the PC's specs
  • checks for the things that PC hosts (Jellyfin, Plex, a Minecraft port, any web page or port)
  • a "keep this PC awake" switch, and the MAC address PCTC needs to wake the PC up

Only needs Python 3.8+ (nothing else to install; `pip install psutil` adds a few extra readings).
Windows: double-click "Start PCTC Server.bat". Mac / Linux: python3 pctc_server.py
Settings live in pctc_config.json next to this file.

It only answers phones that typed the 6-digit pairing code shown on this PC.
Keep it on your home network (or a VPN like Tailscale). Never port-forward it to the internet.
"""
import ctypes, http.server, ipaddress, json, os, platform, random, re, secrets, shutil, socket, socketserver
import ssl, subprocess, sys, threading, time, urllib.error, urllib.parse, urllib.request, uuid
from concurrent.futures import ThreadPoolExecutor

VERSION = "1.0"
HERE = os.path.dirname(os.path.abspath(__file__))
CONFIG_PATH = os.path.join(HERE, "pctc_config.json")
DISCOVERY_PORT = 8791            # the phone shouts PCTC_DISCOVER here
IS_WIN = os.name == "nt"
IS_MAC = sys.platform == "darwin"

DEFAULT_CONFIG = {
    "name": "",                 # empty = this PC's name
    "port": 8790,
    "keep_awake": False,        # stop the PC from sleeping while PCTC Server runs
    "disks": [],                # empty = every drive (Windows) or / (Mac/Linux)
    "services": [               # what PCTC checks on this PC: {"name", "url"} or {"name", "port"} or {"name", "tcp": "host:port"}
        {"name": "Minecraft", "port": 25565},
    ],
    "devices": [],              # paired phones (managed for you)
}

CFG_LOCK = threading.Lock()
CFG = {}


def log(*a):
    print(time.strftime("[%H:%M:%S]"), *a, flush=True)


def load_config():
    global CFG
    cfg = json.loads(json.dumps(DEFAULT_CONFIG))
    if os.path.exists(CONFIG_PATH):
        try:
            with open(CONFIG_PATH, "r", encoding="utf-8") as f:
                cfg.update(json.load(f))
        except Exception as e:
            log("!! pctc_config.json couldn't be read, using defaults:", e)
    if not cfg.get("name"):
        cfg["name"] = (socket.gethostname() or "MY PC").split(".")[0].upper()
    CFG = cfg
    save_config()


def save_config():
    with CFG_LOCK:
        tmp = CONFIG_PATH + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(CFG, f, indent=2)
        os.replace(tmp, CONFIG_PATH)


# ───────────────────────── pairing ─────────────────────────

PAIR = {"code": None, "made": 0.0}
FAILS = {}  # ip -> [timestamps]


def pairing_code():
    if not PAIR["code"] or time.time() - PAIR["made"] > 30 * 60:
        PAIR["code"] = "%06d" % random.SystemRandom().randint(0, 999999)
        PAIR["made"] = time.time()
        log("Pairing code for PCTC:  %s  (works once, for 30 minutes)" % PAIR["code"])
    return PAIR["code"]


def token_ok(tok):
    if not tok:
        return None
    for d in CFG.get("devices", []):
        if secrets.compare_digest(d.get("token", ""), tok):
            return d
    return None


def safe_name(s, fallback="Phone"):
    s = re.sub(r"[^A-Za-z0-9 _.\-]", "", str(s or ""))[:40].strip()
    return s or fallback


# ───────────────────────── live readings ─────────────────────────

try:
    import psutil  # optional
except Exception:
    psutil = None

_cpu_prev = None


def cpu_percent():
    global _cpu_prev
    if psutil:
        return psutil.cpu_percent(interval=None)
    try:
        if IS_WIN:
            idle, kern, user = ctypes.c_ulonglong(), ctypes.c_ulonglong(), ctypes.c_ulonglong()
            ctypes.windll.kernel32.GetSystemTimes(ctypes.byref(idle), ctypes.byref(kern), ctypes.byref(user))
            cur = (idle.value, kern.value + user.value)
        elif os.path.exists("/proc/stat"):
            with open("/proc/stat") as f:
                p = [int(x) for x in f.readline().split()[1:]]
            cur = (p[3] + p[4], sum(p))
        else:
            la = os.getloadavg()[0]
            return round(min(100.0, 100.0 * la / (os.cpu_count() or 1)), 1)
        prev, _cpu_prev = _cpu_prev, cur
        if not prev:
            return None
        idle_d, total_d = cur[0] - prev[0], cur[1] - prev[1]
        return round(max(0.0, min(100.0, 100.0 * (1 - idle_d / total_d))), 1) if total_d > 0 else None
    except Exception:
        return None


def mem_info():
    if psutil:
        m = psutil.virtual_memory()
        return {"used": m.total - m.available, "total": m.total}
    try:
        if IS_WIN:
            class MS(ctypes.Structure):
                _fields_ = [("dwLength", ctypes.c_ulong), ("dwMemoryLoad", ctypes.c_ulong),
                            ("ullTotalPhys", ctypes.c_ulonglong), ("ullAvailPhys", ctypes.c_ulonglong),
                            ("ullTotalPageFile", ctypes.c_ulonglong), ("ullAvailPageFile", ctypes.c_ulonglong),
                            ("ullTotalVirtual", ctypes.c_ulonglong), ("ullAvailVirtual", ctypes.c_ulonglong),
                            ("ullAvailExtendedVirtual", ctypes.c_ulonglong)]
            s = MS()
            s.dwLength = ctypes.sizeof(MS)
            ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(s))
            return {"used": s.ullTotalPhys - s.ullAvailPhys, "total": s.ullTotalPhys}
        if os.path.exists("/proc/meminfo"):
            info = {}
            with open("/proc/meminfo") as f:
                for line in f:
                    k, v = line.split(":", 1)
                    info[k] = int(v.split()[0]) * 1024
            return {"used": info["MemTotal"] - info.get("MemAvailable", info.get("MemFree", 0)), "total": info["MemTotal"]}
    except Exception:
        pass
    return None


def uptime_s():
    try:
        if psutil:
            return int(time.time() - psutil.boot_time())
        if IS_WIN:
            ctypes.windll.kernel32.GetTickCount64.restype = ctypes.c_ulonglong
            return int(ctypes.windll.kernel32.GetTickCount64() / 1000)
        if os.path.exists("/proc/uptime"):
            with open("/proc/uptime") as f:
                return int(float(f.read().split()[0]))
        if IS_MAC:
            out = subprocess.run(["sysctl", "-n", "kern.boottime"], capture_output=True, text=True, timeout=3).stdout
            m = re.search(r"sec = (\d+)", out)
            return int(time.time()) - int(m.group(1)) if m else None
    except Exception:
        pass
    return None


def volume_label(path):
    if not IS_WIN:
        return ""
    try:
        buf = ctypes.create_unicode_buffer(261)
        if ctypes.windll.kernel32.GetVolumeInformationW(ctypes.c_wchar_p(path), buf, 261, None, None, None, None, 0):
            return buf.value
    except Exception:
        pass
    return ""


def disks():
    paths = CFG.get("disks") or []
    if not paths:
        if IS_WIN:
            paths = []
            for c in "CDEFGHIJKLMNOPQRSTUVWXYZ":
                p = "%s:\\" % c
                try:  # 3 = a fixed drive (skips card readers and DVD drives)
                    if ctypes.windll.kernel32.GetDriveTypeW(ctypes.c_wchar_p(p)) == 3:
                        paths.append(p)
                except Exception:
                    if os.path.exists(p):
                        paths.append(p)
        else:
            paths = ["/"] + [p for p in ("/home", "/mnt", "/media", "/srv", "/Volumes/Data") if os.path.ismount(p)]
    out = []
    for p in paths:
        try:
            u = shutil.disk_usage(p)
            if u.total > 0:
                out.append({"path": p, "label": volume_label(p), "used": u.used, "total": u.total})
        except Exception:
            pass
    return out


SLOW = {"temps": {}}  # filled by slow_loop (Windows temperature sensors can take a second to read)


def temps():
    try:
        if psutil and hasattr(psutil, "sensors_temperatures"):
            t = psutil.sensors_temperatures() or {}
            cpu = [x.current for k, arr in t.items() for x in arr if x.current and k in ("coretemp", "k10temp", "cpu_thermal", "zenpower", "acpitz")]
            gpu = [x.current for k, arr in t.items() for x in arr if x.current and k in ("amdgpu", "nouveau", "radeon")]
            out = {}
            if cpu:
                out["cpu"] = round(max(cpu), 1)
            if gpu:
                out["gpu"] = round(max(gpu), 1)
            if out:
                return out
        if not IS_WIN and os.path.isdir("/sys/class/thermal"):
            best = None
            for z in os.listdir("/sys/class/thermal"):
                try:
                    with open(os.path.join("/sys/class/thermal", z, "temp")) as f:
                        v = int(f.read().strip()) / 1000.0
                    if 0 < v < 130:
                        best = v if best is None else max(best, v)
                except Exception:
                    pass
            if best:
                return {"cpu": round(best, 1)}
    except Exception:
        pass
    return dict(SLOW["temps"])


def local_addrs():
    addrs = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            addrs.add(info[4][0])
    except Exception:
        pass
    try:  # the address used to reach the LAN
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))
        addrs.add(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    if psutil:
        try:
            for nic in psutil.net_if_addrs().values():
                for a in nic:
                    if a.family == socket.AF_INET:
                        addrs.add(a.address)
        except Exception:
            pass
    good = [a for a in addrs if not a.startswith("127.") and not a.startswith("169.254.")]

    def rank(a):  # home network first, Tailscale (100.64/10) second
        ip = ipaddress.ip_address(a)
        if ip in ipaddress.ip_network("100.64.0.0/10"):
            return 1
        return 0 if ip.is_private else 2
    return sorted(good, key=rank)


# ───────────────────────── specs (read once at start) ─────────────────────────

SPECS = {"os": platform.system(), "os_version": platform.release(), "cpu": {"model": platform.processor() or "", "cores": None,
         "threads": os.cpu_count()}, "gpu": [], "mac": None}


def run(cmd, timeout=15):
    try:
        flags = 0x08000000 if IS_WIN else 0  # CREATE_NO_WINDOW
        return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, creationflags=flags).stdout.strip()
    except Exception:
        return ""


def powershell(script, timeout=20):
    return run(["powershell", "-NoProfile", "-NonInteractive", "-Command", script], timeout)


def read_specs():
    try:
        if IS_WIN:
            import winreg
            with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"HARDWARE\DESCRIPTION\System\CentralProcessor\0") as k:
                SPECS["cpu"]["model"] = winreg.QueryValueEx(k, "ProcessorNameString")[0].strip()
            with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\Microsoft\Windows NT\CurrentVersion") as k:
                def val(n, d=""):
                    try:
                        return str(winreg.QueryValueEx(k, n)[0])
                    except OSError:
                        return d
                name, build = val("ProductName", "Windows"), val("CurrentBuild", "0")
                if build.isdigit() and int(build) >= 22000:
                    name = name.replace("Windows 10", "Windows 11")  # Windows 11 still calls itself 10 here
                SPECS["os"], SPECS["os_version"] = name, val("DisplayVersion") or val("ReleaseId")
            gpus = []
            cls = r"SYSTEM\CurrentControlSet\Control\Class\{4d36e968-e325-11ce-bfc1-08002be10318}"
            with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, cls) as base:
                for i in range(winreg.QueryInfoKey(base)[0]):
                    sub = winreg.EnumKey(base, i)
                    if not sub.isdigit():
                        continue
                    try:
                        with winreg.OpenKey(base, sub) as k:
                            desc = winreg.QueryValueEx(k, "DriverDesc")[0]
                            try:
                                vram = int(winreg.QueryValueEx(k, "HardwareInformation.qwMemorySize")[0])
                            except OSError:
                                vram = None
                            if desc and "Basic Display" not in desc and "Remote" not in desc and desc not in [g["name"] for g in gpus]:
                                gpus.append({"name": desc, "vram": vram})
                    except OSError:
                        pass
            SPECS["gpu"] = gpus
        elif IS_MAC:
            SPECS["cpu"]["model"] = run(["sysctl", "-n", "machdep.cpu.brand_string"]) or platform.machine()
            SPECS["os"], SPECS["os_version"] = "macOS", platform.mac_ver()[0]
            c = run(["sysctl", "-n", "hw.physicalcpu"])
            SPECS["cpu"]["cores"] = int(c) if c.isdigit() else None
        else:
            if os.path.exists("/proc/cpuinfo"):
                with open("/proc/cpuinfo") as f:
                    txt = f.read()
                m = re.search(r"model name\s*:\s*(.+)", txt)
                if m:
                    SPECS["cpu"]["model"] = m.group(1).strip()
                cores = {(a, b) for a, b in re.findall(r"physical id\s*:\s*(\d+)[\s\S]*?core id\s*:\s*(\d+)", txt)}
                if cores:
                    SPECS["cpu"]["cores"] = len(cores)
            if os.path.exists("/etc/os-release"):
                with open("/etc/os-release") as f:
                    m = re.search(r'PRETTY_NAME="?([^"\n]+)', f.read())
                if m:
                    SPECS["os"], SPECS["os_version"] = m.group(1), ""
            lspci = run(["lspci"], 5)
            SPECS["gpu"] = [{"name": re.sub(r"^.*?: ", "", l), "vram": None} for l in lspci.splitlines() if "VGA" in l or "3D controller" in l]
    except Exception as e:
        log("!! couldn't read some specs:", e)
    if psutil:
        try:
            SPECS["cpu"]["cores"] = psutil.cpu_count(logical=False)
        except Exception:
            pass
    if IS_WIN and not SPECS["cpu"]["cores"]:
        c = powershell("(Get-CimInstance Win32_Processor | Measure-Object -Property NumberOfCores -Sum).Sum")
        SPECS["cpu"]["cores"] = int(c) if c.isdigit() else None
    SPECS["mac"] = find_mac()


def find_mac():
    lan = (local_addrs() or [None])[0]
    if psutil and lan:
        try:
            for nic, addrs in psutil.net_if_addrs().items():
                if any(a.family == socket.AF_INET and a.address == lan for a in addrs):
                    for a in addrs:
                        if a.family == psutil.AF_LINK and re.match(r"^([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}$", a.address or ""):
                            return a.address.replace("-", ":").upper()
        except Exception:
            pass
    if IS_WIN and lan:
        out = powershell("(Get-NetIPAddress -IPAddress '%s' | Get-NetAdapter).MacAddress" % lan)
        if re.match(r"^([0-9A-Fa-f]{2}-){5}[0-9A-Fa-f]{2}$", out):
            return out.replace("-", ":").upper()
    n = uuid.getnode()
    if not (n >> 40) & 1:  # a real (not made-up) MAC address
        return ":".join("%02X" % ((n >> s) & 0xFF) for s in range(40, -8, -8))
    return None


def windows_temps():
    """Windows hides CPU temperatures. If LibreHardwareMonitor (or OpenHardwareMonitor) is running, we can read its sensors."""
    for ns in ("root/LibreHardwareMonitor", "root/OpenHardwareMonitor"):
        out = powershell("Get-CimInstance -Namespace %s -ClassName Sensor -ErrorAction Stop | Where-Object SensorType -eq 'Temperature' | "
                         "Select-Object Name,Identifier,Value | ConvertTo-Json -Compress" % ns, 12)
        if not out.startswith(("[", "{")):
            continue
        try:
            rows = json.loads(out)
            rows = rows if isinstance(rows, list) else [rows]
        except Exception:
            continue
        res, cpu, gpu = {}, [], []
        for r in rows:
            name, ident, v = str(r.get("Name", "")), str(r.get("Identifier", "")), r.get("Value")
            if not isinstance(v, (int, float)) or not 0 < v < 130:
                continue
            if re.match(r"^/[a-z]*cpu", ident):          # /amdcpu/0/temperature/2, /intelcpu/0/...
                cpu.append((("Package" in name or "Tctl" in name or "Tdie" in name), v))
            elif re.match(r"^/[a-z\-]*gpu", ident):     # /gpu-nvidia/0/..., /nvidiagpu/0/..., /atigpu/0/...
                gpu.append((("Core" in name), v))
        if cpu:
            res["cpu"] = round(max(cpu)[1] if any(p for p, _ in cpu) else max(v for _, v in cpu), 1)
        if gpu:
            res["gpu"] = round(max(gpu)[1] if any(p for p, _ in gpu) else max(v for _, v in gpu), 1)
        if res:
            return res
    return {}


def slow_loop():
    while True:
        if IS_WIN:
            try:
                SLOW["temps"] = windows_temps()
            except Exception:
                SLOW["temps"] = {}
            time.sleep(15 if SLOW["temps"] else 120)
        else:
            return


# ───────────────────────── keep awake + start with Windows ─────────────────────────

AWAKE = {"proc": None, "applied": False}


def awake_loop():
    """Windows: one thread holds the 'system required' flag while keep_awake is on. Mac/Linux: a helper process does it."""
    while True:
        want = bool(CFG.get("keep_awake"))
        try:
            if IS_WIN:
                ES_CONTINUOUS, ES_SYSTEM_REQUIRED = 0x80000000, 0x00000001
                ctypes.windll.kernel32.SetThreadExecutionState(ES_CONTINUOUS | (ES_SYSTEM_REQUIRED if want else 0))
                AWAKE["applied"] = want
            else:
                p = AWAKE["proc"]
                if want and (p is None or p.poll() is not None):
                    cmd = (["caffeinate", "-i", "-w", str(os.getpid())] if IS_MAC else
                           ["systemd-inhibit", "--what=sleep:idle", "--who=PCTC Server", "--why=Keeping the PC awake for PCTC", "sleep", "infinity"])
                    try:
                        AWAKE["proc"] = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                    except Exception:
                        AWAKE["proc"] = None
                elif not want and p is not None:
                    p.terminate()
                    AWAKE["proc"] = None
                AWAKE["applied"] = want and AWAKE["proc"] is not None
        except Exception:
            AWAKE["applied"] = False
        AWAKE_EVT.wait(30)
        AWAKE_EVT.clear()


AWAKE_EVT = threading.Event()

STARTUP_FILE = os.path.join(os.environ.get("APPDATA", ""), r"Microsoft\Windows\Start Menu\Programs\Startup", "PCTC Server.vbs") if IS_WIN else None


def autostart_on():
    return bool(STARTUP_FILE and os.path.exists(STARTUP_FILE))


def set_autostart(on):
    if not IS_WIN:
        print("Starting with the computer is only set up for Windows here. On Mac/Linux add this to your login items:")
        print("   %s %s" % (sys.executable, os.path.abspath(__file__)))
        return
    if on:
        q = lambda s: s.replace('"', '""')
        vbs = ('Set sh = CreateObject("WScript.Shell")\r\nsh.CurrentDirectory = "%s"\r\n'
               'sh.Run """%s"" ""%s""", 7, False\r\n') % (q(HERE), q(sys.executable), q(os.path.abspath(__file__)))
        with open(STARTUP_FILE, "w", encoding="utf-8") as f:
            f.write(vbs)
        print("PCTC Server will now start (minimized) whenever you sign in to Windows.")
    else:
        if os.path.exists(STARTUP_FILE):
            os.remove(STARTUP_FILE)
        print("PCTC Server will no longer start with Windows.")


# ───────────────────────── service checks ─────────────────────────

def http_get(url, timeout=2.5):
    req = urllib.request.Request(url, headers={"User-Agent": "pctc-server"})
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE  # local services often use self-signed certificates
    with urllib.request.urlopen(req, timeout=timeout, context=ctx) as r:
        return r.status


def tcp_open(host, port, timeout=1.5):
    try:
        with socket.create_connection((host, int(port)), timeout=timeout):
            return True
    except Exception:
        return False


def check_service(s):
    t0 = time.time()
    ok, detail = False, ""
    try:
        if s.get("url"):
            code = http_get(s["url"])
            ok, detail = 200 <= code < 400, "HTTP %d" % code
        elif s.get("port"):
            ok = tcp_open("127.0.0.1", s["port"])
            detail = "PORT %s %s" % (s["port"], "OPEN" if ok else "CLOSED")
        elif s.get("tcp"):
            host, port = str(s["tcp"]).rsplit(":", 1)
            ok = tcp_open(host, port)
            detail = "%s %s" % (s["tcp"], "OPEN" if ok else "CLOSED")
    except urllib.error.HTTPError as e:
        ok, detail = e.code < 500, "HTTP %d" % e.code
    except Exception:
        ok, detail = False, "NOT ANSWERING"
    return {"name": s.get("name", "?"), "ok": ok, "detail": detail, "ms": int((time.time() - t0) * 1000)}


def clean_services(lst):
    out = []
    for s in (lst or [])[:20]:
        if not isinstance(s, dict):
            continue
        name = safe_name(s.get("name"), "Service")
        url = str(s.get("url") or "").strip()
        if url:
            if re.match(r"^https?://[^\s]+$", url, re.I) and len(url) < 300:
                out.append({"name": name, "url": url})
            continue
        try:
            port = int(s.get("port") or 0)
        except (TypeError, ValueError):
            port = 0
        if 0 < port < 65536:
            out.append({"name": name, "port": port})
        elif re.match(r"^[A-Za-z0-9.\-]+:\d{1,5}$", str(s.get("tcp") or "")):
            out.append({"name": name, "tcp": s["tcp"]})
    return out


# ───────────────────────── status ─────────────────────────

POOL = ThreadPoolExecutor(max_workers=8)
_status_cache = {"t": 0, "data": None}
_status_lock = threading.Lock()


def hello():
    return {"app": "pctc-server", "version": VERSION, "name": CFG["name"], "port": CFG["port"], "addrs": local_addrs()}


def status():
    with _status_lock:  # several phones at once share one fresh reading
        if time.time() - _status_cache["t"] < 2.5 and _status_cache["data"]:
            return _status_cache["data"]
        futs = [POOL.submit(check_service, s) for s in CFG.get("services", [])]
        cpu = dict(SPECS["cpu"])
        cpu["percent"] = cpu_percent()
        data = {
            "name": CFG["name"], "version": VERSION, "python": platform.python_version(), "host": socket.gethostname(),
            "os": SPECS["os"], "os_version": SPECS["os_version"], "uptime": uptime_s(),
            "cpu": cpu, "gpu": SPECS["gpu"], "mem": mem_info(), "disks": disks(), "temps": temps(),
            "addrs": local_addrs(), "mac": SPECS["mac"],
            "keep_awake": bool(CFG.get("keep_awake")) and AWAKE["applied"],
            "autostart": autostart_on() if IS_WIN else None,
            "services": [f.result() for f in futs],
            "time": int(time.time() * 1000),
        }
        _status_cache.update(t=time.time(), data=data)
        return data


# ───────────────────────── web server ─────────────────────────

PAGE = """<!DOCTYPE html><html><head><meta charset="utf-8"><meta http-equiv="refresh" content="30">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>PCTC Server</title>
<style>body{margin:0;min-height:100vh;display:grid;place-items:center;background:#07030f;color:#eee;font:16px system-ui,sans-serif}
.box{max-width:520px;padding:32px;border:1px solid #b44cff;box-shadow:0 0 30px #b44cff55;background:#120822}
h1{margin:0 0 4px;color:#b44cff;letter-spacing:.2em;font-size:22px}.code{font:700 54px ui-monospace,monospace;letter-spacing:.25em;color:#fff;
text-shadow:0 0 18px #b44cff;margin:18px 0}.dim{color:#9a8fb0;font-size:14px;line-height:1.5}b{color:#ff3df2}</style></head>
<body><div class="box"><h1>PCTC SERVER</h1><div class="dim">%(name)s · v%(version)s</div>%(body)s
<p class="dim">Address: <b>%(addrs)s</b> · port %(port)s<br>Paired phones: %(devices)s</p></div></body></html>"""


class Handler(http.server.BaseHTTPRequestHandler):
    server_version = "PCTCServer/" + VERSION
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # quiet: only errors are logged
        pass

    def send_json(self, obj, code=200):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def read_json(self):
        n = int(self.headers.get("Content-Length") or 0)
        if n > 200_000:
            raise ValueError("too big")
        return json.loads((self.rfile.read(n) if n else b"") or b"{}")

    def route(self):
        return urllib.parse.urlparse(self.path).path.rstrip("/") or "/"

    def device(self):
        return token_ok(self.headers.get("X-PCTC-Token") or self.headers.get("X-Nova-Token"))

    def do_GET(self):
        try:
            r = self.route()
            if r == "/":
                local = self.client_address[0] in ("127.0.0.1", "::1")
                body = ('<p class="dim">Type this code in PCTC › Servers › Add server › PC:</p><div class="code">%s</div>' % pairing_code()
                        if local else '<p class="dim">Open this page on the PC itself (http://localhost:%d) to see the pairing code.</p>' % CFG["port"])
                page = (PAGE % {"name": CFG["name"], "version": VERSION, "body": body, "addrs": ", ".join(local_addrs()) or "?",
                                "port": CFG["port"], "devices": ", ".join(d["name"] for d in CFG["devices"]) or "none yet"}).encode()
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(page)))
                self.end_headers()
                return self.wfile.write(page)
            if r == "/api/hello":
                return self.send_json(hello())
            if not self.device():
                return self.send_json({"error": "unauthorized"}, 401)
            if r == "/api/status":
                return self.send_json(status())
            if r == "/api/services":
                return self.send_json({"services": CFG.get("services", [])})
            return self.send_json({"error": "not found"}, 404)
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception as e:
            log("GET error", self.path, e)
            try:
                self.send_json({"error": "server error"}, 500)
            except Exception:
                pass

    def do_POST(self):
        try:
            r = self.route()
            ip = self.client_address[0]
            if r == "/api/pair":
                now = time.time()
                FAILS[ip] = [t for t in FAILS.get(ip, []) if now - t < 600]
                if len(FAILS[ip]) >= 6:
                    return self.send_json({"error": "too many tries, wait 10 minutes"}, 429)
                body = self.read_json()
                if str(body.get("code", "")).strip() != pairing_code():
                    FAILS[ip].append(now)
                    return self.send_json({"error": "wrong code"}, 403)
                dev = {"id": safe_name(body.get("device_id"), secrets.token_hex(6)), "name": safe_name(body.get("name")),
                       "token": secrets.token_urlsafe(32), "paired": int(now)}
                with CFG_LOCK:
                    CFG["devices"] = [d for d in CFG["devices"] if d["id"] != dev["id"]] + [dev]
                save_config()
                PAIR["code"] = None  # each code works once
                log("Paired:", dev["name"], "(" + ip + ")")
                pairing_code()
                return self.send_json({"token": dev["token"], "name": CFG["name"], "addrs": local_addrs()})
            dev = self.device()
            if not dev:
                return self.send_json({"error": "unauthorized"}, 401)
            body = self.read_json()
            if r == "/api/keepawake":
                CFG["keep_awake"] = bool(body.get("on"))
                save_config()
                AWAKE_EVT.set()
                time.sleep(0.3)
                _status_cache["t"] = 0
                log("Keep this PC awake:", "ON" if CFG["keep_awake"] else "OFF", "(from %s)" % dev["name"])
                return self.send_json({"ok": True, "keep_awake": CFG["keep_awake"]})
            if r == "/api/services":
                CFG["services"] = clean_services(body.get("services"))
                save_config()
                _status_cache["t"] = 0
                log("Service checks updated from %s:" % dev["name"], ", ".join(s["name"] for s in CFG["services"]) or "none")
                return self.send_json({"ok": True, "services": CFG["services"]})
            return self.send_json({"error": "not found"}, 404)
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception as e:
            log("POST error", self.path, e)
            try:
                self.send_json({"error": "bad request"}, 400)
            except Exception:
                pass


class ThreadingServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = not IS_WIN  # on Windows this would let two servers share the port


def discovery_loop():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.bind(("", DISCOVERY_PORT))
    except Exception as e:
        log("!! Finding this PC from the phone is off (UDP port %d busy?). Type its address in PCTC instead." % DISCOVERY_PORT, e)
        return
    while True:
        try:
            data, addr = s.recvfrom(256)
            if data.strip() == b"PCTC_DISCOVER":
                s.sendto(json.dumps(hello()).encode(), addr)
        except Exception:
            time.sleep(0.5)


def main():
    if len(sys.argv) >= 3 and sys.argv[1] == "--autostart":
        want = sys.argv[2].lower()
        set_autostart(not autostart_on() if want == "toggle" else want in ("on", "1", "yes"))
        return
    load_config()
    port = int(CFG["port"])
    try:
        httpd = ThreadingServer(("0.0.0.0", port), Handler)
    except OSError as e:
        print("Port %d is already in use. Is PCTC Server already running? (%s)" % (port, e))
        return
    for f in (discovery_loop, awake_loop, slow_loop):
        threading.Thread(target=f, daemon=True).start()
    cpu_percent()
    read_specs()
    addrs = ", ".join(local_addrs()) or "?"
    print("=" * 60)
    print("  PCTC SERVER v%s  ·  %s" % (VERSION, CFG["name"]))
    print("  This PC   : %s  ·  %s" % (SPECS["os"] + (" " + SPECS["os_version"] if SPECS["os_version"] else ""), SPECS["cpu"]["model"] or "?"))
    print("  Address   : %s  (port %d)" % (addrs, port))
    print("  Keep awake: %s   ·   Starts with Windows: %s" % ("ON" if CFG["keep_awake"] else "OFF",
                                                             ("YES" if autostart_on() else "NO") if IS_WIN else "n/a"))
    print("  Page      : http://localhost:%d" % port)
    print("-" * 60)
    print("  In PCTC: Servers › + Add server › PC with PCTC Server,")
    print("  then type the pairing code below. Keep this window open.")
    print("=" * 60)
    pairing_code()
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("\nPCTC Server stopped.")


if __name__ == "__main__":
    main()
