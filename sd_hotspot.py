"""
Windows 10/11 Mobile Hotspot controller for Secure Drop (zero admin privileges required).

Uses WinRT `NetworkOperatorTetheringManager` via a hidden PowerShell worker:
  - Explicitly binds to the physical WLAN adapter (works even when VPN TUN like neko-tun is active!);
  - Keeps the laptop's existing Wi-Fi / Ethernet internet connection active;
  - Prefers 5 GHz band (`FiveGigahertz`) when supported, cleanly falling back to `Auto`
    (which shares the upstream 5 GHz channel at full speed on Intel Wi-Fi 6/6E cards);
  - Exposes SSID, passphrase, band, and operational state for Wi-Fi QR quick-connect.
"""
from __future__ import annotations

import json
import subprocess
import sys
from dataclasses import dataclass


@dataclass(frozen=True)
class HotspotStatus:
    supported: bool
    active: bool
    ssid: str = ""
    passphrase: str = ""
    band: str = ""
    supports_5ghz: bool = False
    error: str = ""


_PS_PRELUDE = r"""
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$asTaskOp = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
})[0]
$asTaskAct = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncAction'
})[0]
function AwaitOp($op, $t) {
    $task = $asTaskOp.MakeGenericMethod($t).Invoke($null, @($op))
    $task.Wait(-1) | Out-Null
    return $task.Result
}
function AwaitAct($act) {
    $task = $asTaskAct.Invoke($null, @($act))
    $task.Wait(-1) | Out-Null
}
$ni = [Windows.Networking.Connectivity.NetworkInformation,Windows.Networking.Connectivity,ContentType=WindowsRuntime]
$allProfiles = @($ni::GetConnectionProfiles())
$wlanProfile = $allProfiles | Where-Object { $_.IsWlanConnectionProfile -and $null -ne $_.NetworkAdapter } |
    Sort-Object { if ($_.GetNetworkConnectivityLevel().ToString() -eq 'InternetAccess') { 0 } else { 1 } } |
    Select-Object -First 1
$profile = $ni::GetInternetConnectionProfile()
if ($null -eq $profile -or ($null -ne $wlanProfile -and -not $profile.IsWlanConnectionProfile)) {
    if ($null -ne $wlanProfile) { $profile = $wlanProfile }
}
if ($null -eq $profile -and $allProfiles.Count -gt 0) { $profile = $allProfiles[0] }
if ($null -eq $profile) {
    @{ supported = $false; active = $false; error = 'No active Windows network profile found' } | ConvertTo-Json -Compress
    exit 0
}
$tmType = [Windows.Networking.NetworkOperators.NetworkOperatorTetheringManager,Windows.Networking.NetworkOperators,ContentType=WindowsRuntime]
if ($null -ne $wlanProfile -and $null -ne $wlanProfile.NetworkAdapter) {
    $mgr = $tmType::CreateFromConnectionProfile($profile, $wlanProfile.NetworkAdapter)
} else {
    $mgr = $tmType::CreateFromConnectionProfile($profile)
}
$cfg = $mgr.GetCurrentAccessPointConfiguration()
$bandType = [Windows.Networking.NetworkOperators.TetheringWiFiBand,Windows.Networking.NetworkOperators,ContentType=WindowsRuntime]
$has5 = AwaitOp ($cfg.IsBandSupportedAsync($bandType::FiveGigahertz)) ([bool])
"""

_PS_STATUS = _PS_PRELUDE + r"""
@{
    supported = $true
    active = ($mgr.TetheringOperationalState.ToString() -eq 'On')
    ssid = $cfg.Ssid
    passphrase = $cfg.Passphrase
    band = $cfg.Band.ToString()
    supports_5ghz = $has5
    error = ''
} | ConvertTo-Json -Compress
"""

_PS_START = _PS_PRELUDE + r"""
$resType = [Windows.Networking.NetworkOperators.NetworkOperatorTetheringOperationResult,Windows.Networking.NetworkOperators,ContentType=WindowsRuntime]
$res = $null
if ($mgr.TetheringOperationalState.ToString() -ne 'On') {
    # Only change band if pinned to slow 2.4 GHz; Auto on Intel Wi-Fi 6/6E shares active 5 GHz at full speed
    # without resetting the virtual Wi-Fi Direct adapter.
    if ($has5 -and $cfg.Band.ToString() -eq 'TwoPointFourGigahertz') {
        try {
            $cfg.Band = $bandType::Auto
            AwaitAct ($mgr.ConfigureAccessPointAsync($cfg))
            Start-Sleep -Milliseconds 1200
        } catch {}
    }
    $res = AwaitOp ($mgr.StartTetheringAsync()) ($resType)
    if ($res.Status.ToString() -ne 'Success') {
        Start-Sleep -Milliseconds 1500
        $res = AwaitOp ($mgr.StartTetheringAsync()) ($resType)
    }
}
$cfg2 = $mgr.GetCurrentAccessPointConfiguration()
$on = ($mgr.TetheringOperationalState.ToString() -eq 'On')
$err = if ($on) { '' } else {
    $st = if ($null -ne $res) { "$($res.Status) $($res.AdditionalErrorMessage)".Trim() } else { 'Unknown' }
    "Не удалось запустить точку доступа ($st)"
}
@{
    supported = $true
    active = $on
    ssid = $cfg2.Ssid
    passphrase = $cfg2.Passphrase
    band = $cfg2.Band.ToString()
    supports_5ghz = $has5
    error = $err
} | ConvertTo-Json -Compress
"""

_PS_STOP = _PS_PRELUDE + r"""
$resType = [Windows.Networking.NetworkOperators.NetworkOperatorTetheringOperationResult,Windows.Networking.NetworkOperators,ContentType=WindowsRuntime]
if ($mgr.TetheringOperationalState.ToString() -eq 'On') {
    $null = AwaitOp ($mgr.StopTetheringAsync()) ($resType)
}
$cfg2 = $mgr.GetCurrentAccessPointConfiguration()
@{
    supported = $true
    active = ($mgr.TetheringOperationalState.ToString() -eq 'On')
    ssid = $cfg2.Ssid
    passphrase = $cfg2.Passphrase
    band = $cfg2.Band.ToString()
    supports_5ghz = $has5
    error = ''
} | ConvertTo-Json -Compress
"""


def _run_ps(script: str, timeout: float = 22.0) -> HotspotStatus:
    if sys.platform != "win32":
        return HotspotStatus(False, False, error="Раздача Wi-Fi поддерживается только на Windows 10/11")
    try:
        creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        p = subprocess.run(
            ["powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", script],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
            creationflags=creationflags,
        )
        out = (p.stdout or "").strip()
        line = ""
        for ln in reversed(out.splitlines()):
            ln = ln.strip()
            if ln.startswith("{") and ln.endswith("}"):
                line = ln
                break
        if not line:
            err = (p.stderr or out or f"код {p.returncode}").strip()
            return HotspotStatus(False, False, error=f"Ошибка WinRT: {err[:160]}")
        data = json.loads(line)
        return HotspotStatus(
            supported=bool(data.get("supported", False)),
            active=bool(data.get("active", False)),
            ssid=str(data.get("ssid", "")),
            passphrase=str(data.get("passphrase", "")),
            band=str(data.get("band", "")),
            supports_5ghz=bool(data.get("supports_5ghz", False)),
            error=str(data.get("error", "")),
        )
    except subprocess.TimeoutExpired:
        return HotspotStatus(False, False, error="Таймаут управления точкой доступа Windows")
    except Exception as e:
        return HotspotStatus(False, False, error=f"{type(e).__name__}: {e}")


def get_status() -> HotspotStatus:
    return _run_ps(_PS_STATUS, timeout=12.0)


def start_hotspot() -> HotspotStatus:
    return _run_ps(_PS_START, timeout=25.0)


def stop_hotspot() -> HotspotStatus:
    return _run_ps(_PS_STOP, timeout=15.0)


def band_label(band: str) -> str:
    return {
        "FiveGigahertz": "5 ГГц",
        "TwoPointFourGigahertz": "2.4 ГГц",
        "Auto": "Авто (5 ГГц приоритет)",
    }.get(band, band or "Wi-Fi")


def wifi_qr_string(ssid: str, passphrase: str) -> str:
    """Standard WPA Wi-Fi QR payload recognized by Android Camera & Secure Drop."""
    def esc(s: str) -> str:
        for ch in ("\\", ";", ",", ":", '"'):
            s = s.replace(ch, "\\" + ch)
        return s

    return f"WIFI:T:WPA;S:{esc(ssid)};P:{esc(passphrase)};;"
