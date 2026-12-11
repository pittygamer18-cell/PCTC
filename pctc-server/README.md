# PCTC Server

A small free companion for the **Servers** tab in PCTC. Run it on any PC (Windows, Mac or Linux) and PCTC can show:

- live CPU, RAM, drive space and temperatures, uptime, and the PC's specs (CPU, GPU, RAM, Windows version)
- checks for what that PC hosts: Jellyfin, Plex, a Minecraft port, any web page or port
- a **Keep this PC awake** switch
- the MAC address PCTC uses to switch the PC on with Wake-on-LAN

It needs **Python 3.8 or newer** and nothing else.

## Start it

**Windows:** install Python from [python.org](https://www.python.org/downloads/) (tick *Add python.exe to PATH*), then double-click **Start PCTC Server.bat**. If Windows Firewall asks, allow it on **private networks**.

**Mac / Linux:** `python3 pctc_server.py`

Keep the window open (minimizing is fine). To have it start by itself whenever you sign in to Windows, double-click **Start with Windows (on-off).bat** (run it again to turn that off).

## Add it in PCTC

Servers › **+ Add server** › **PC with PCTC Server**. PCTC finds the PC on your Wi-Fi; pick it and type the 6-digit pairing code shown in the PCTC Server window (also at http://localhost:8790 on that PC). Each code works once.

## Good to know

- Settings are in `pctc_config.json` next to the script (created on first start): the PC's display name, port (8790), service checks and paired phones. Service checks can also be added from the phone.
- **Temperatures on Windows:** Windows doesn't share CPU temperatures with apps. Run [LibreHardwareMonitor](https://github.com/LibreHardwareMonitor/LibreHardwareMonitor) in the background and PCTC Server picks them up. On Linux they work as is. `pip install psutil` adds a few extra readings everywhere.
- **Wake-on-LAN** also has to be switched on in the PC's BIOS and in the network adapter's settings (Device Manager › network adapter › Power Management / Advanced › Wake on Magic Packet). It works best over a cable.
- Only phones you paired can read anything beyond the PC's name. Keep PCTC Server on your home network (or a VPN like Tailscale) and **never** port-forward it to the internet.
- It also works side by side with a NOVA server on the same PC (different ports).
