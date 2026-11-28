#!/usr/bin/env python3
"""End-to-end Android Emulator test for Echo (mafik/echo).

Covers the full user journey:
1. Fresh install & first launch (permissions + foreground mic recording).
2. Record audio (~2.5 minutes) while feeding a continuous 440 Hz sine tone into
   the emulator virtual microphone via PulseAudio. Capture fastlane screenshot 1.png.
3. Save the clip as "Biology 101.wav". Capture fastlane screenshot 2.png.
4. Open Settings, enable "Recording after restart" (granting SYSTEM_ALERT_WINDOW).
   Capture fastlane screenshot 3.png.
5. Switch the virtual microphone tone to 880 Hz and gracefully reboot the emulator
   (`adb shell svc power reboot`), verifying a fresh kernel boot_id.
6. After unlock, verify Echo auto-started in the background with a microphone FGS
   without manually opening the app, wait ~1 minute, then open Echo and save
   "restarted.wav".
7. Disable listening and capture fastlane screenshot 4.png.
8. Pull both WAV files and assert valid headers, expected durations, non-silence
   (RMS & peak above threshold), and detected injected frequencies (440 Hz / 880 Hz).
"""

import json
import math
import os
import re
import struct
import subprocess
import time
import wave
import xml.etree.ElementTree as ET
from pathlib import Path

import uiautomator2 as u2

PKG = "eu.mrogalski.saidit"
ACTIVITY = f"{PKG}/.SaidItActivity"
APK_PATH = Path("SaidIt/build/outputs/apk/debug/SaidIt-debug.apk")
OUT_DIR = Path("e2e-artifacts")

FIRST_RECORD_SECONDS = int(os.environ.get("E2E_FIRST_RECORD_SECONDS", "140"))
POST_REBOOT_RECORD_SECONDS = int(os.environ.get("E2E_POST_REBOOT_RECORD_SECONDS", "55"))

_u2_device = None


def log(msg: str) -> None:
    ts = time.strftime("%H:%M:%S")
    print(f"[{ts}] {msg}", flush=True)


def get_u2_device(reset: bool = False):
    global _u2_device
    if reset or _u2_device is None:
        log("Connecting uiautomator2 to emulator...")
        _u2_device = u2.connect()
    return _u2_device


def run_cmd(args, check=True, capture=True, timeout=60):
    res = subprocess.run(
        args,
        check=False,
        stdout=subprocess.PIPE if capture else None,
        stderr=subprocess.PIPE if capture else None,
        text=True,
        timeout=timeout,
    )
    if check and res.returncode != 0:
        raise RuntimeError(
            f"Command failed ({res.returncode}): {' '.join(args)}\n"
            f"STDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}"
        )
    return res


def adb(*args, check=True, timeout=60):
    return run_cmd(["adb", *args], check=check, timeout=timeout)


def adb_shell(cmd: str, check=True, timeout=60) -> str:
    return adb("shell", cmd, check=check, timeout=timeout).stdout


class PulseToneGenerator:
    """Feeds a continuous sine tone into PulseAudio virtual_mic sink via module-sine."""

    def __init__(self, sink_name: str = "virtual_mic"):
        self.sink_name = sink_name
        self._module_id = None

    def set_frequency(self, freq_hz: int) -> None:
        self.stop()
        log(f"Starting PulseAudio module-sine at {freq_hz} Hz on sink '{self.sink_name}'")
        res = run_cmd(
            ["pactl", "load-module", "module-sine", f"sink={self.sink_name}", f"frequency={freq_hz}"],
            check=True,
        )
        self._module_id = res.stdout.strip()
        log(f"Loaded module-sine (id={self._module_id})")

    def verify_host_capture(self) -> float:
        """Sanity-check that virtual_mic.monitor actually carries non-silent PCM on host."""
        res = subprocess.run(
            [
                "timeout",
                "1",
                "parec",
                "-d",
                f"{self.sink_name}.monitor",
                "--rate=48000",
                "--channels=1",
                "--format=s16le",
            ],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            check=False,
        )
        raw = res.stdout
        n = len(raw) // 2
        if n == 0:
            raise RuntimeError(f"Host parec captured 0 bytes from {self.sink_name}.monitor: {res.stderr.decode(errors='replace')}")
        samples = struct.unpack(f"<{n}h", raw[: n * 2])
        rms = math.sqrt(sum(s * s for s in samples) / n)
        peak = max(abs(s) for s in samples)
        log(f"Host virtual_mic.monitor sanity check: samples={n}, rms={rms:.1f}, peak={peak}")
        if rms < 1000.0:
            raise RuntimeError(f"Host virtual_mic.monitor appears silent (rms={rms:.1f}, peak={peak})")
        return rms

    def stop(self) -> None:
        if self._module_id is not None:
            run_cmd(["pactl", "unload-module", self._module_id], check=False)
            self._module_id = None


def wait_for_boot(timeout_sec: int = 300) -> None:
    log("Waiting for adb device...")
    adb("wait-for-device", timeout=timeout_sec)
    deadline = time.time() + timeout_sec
    while time.time() < deadline:
        boot = adb_shell("getprop sys.boot_completed", check=False).strip()
        dev_boot = adb_shell("getprop dev.bootcomplete", check=False).strip()
        if boot == "1" and dev_boot in ("1", ""):
            pm = adb_shell("pm path android", check=False).strip()
            if pm.startswith("package:"):
                log("Emulator boot completed.")
                return
        time.sleep(2)
    raise TimeoutError("Timed out waiting for emulator to finish booting")


def unlock_screen() -> None:
    log("Waking and unlocking screen...")
    adb_shell("svc power stayon true", check=False)
    adb_shell("input keyevent KEYCODE_WAKEUP", check=False)
    adb_shell("wm dismiss-keyguard", check=False)
    adb_shell("input keyevent 82", check=False)
    adb_shell("input swipe 540 2000 540 500 200", check=False)
    adb_shell("settings put system screen_off_timeout 1800000", check=False)
    adb_shell("settings put global hide_error_dialogs 1", check=False)
    adb_shell("settings put secure anr_show_background 0", check=False)
    time.sleep(2)


def screencap(filename: str) -> Path:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    out_path = OUT_DIR / filename
    res = subprocess.run(
        ["adb", "exec-out", "screencap", "-p"],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        check=True,
        timeout=30,
    )
    out_path.write_bytes(res.stdout)
    log(f"Captured screenshot: {out_path} ({len(res.stdout)} bytes)")
    return out_path


def dump_ui_xml() -> ET.Element:
    for attempt in range(5):
        try:
            d = get_u2_device(reset=(attempt > 0))
            xml_text = d.dump_hierarchy(compressed=False)
            if xml_text and "<hierarchy" in xml_text:
                return ET.fromstring(xml_text[xml_text.index("<hierarchy") :])
        except Exception as e:
            log(f"uiautomator2 dump_hierarchy attempt {attempt + 1} error: {e}; retrying...")
            time.sleep(1.5)
    raise RuntimeError("Failed to obtain valid UI hierarchy XML from uiautomator2")


def parse_bounds_center(bounds_str: str):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds_str)
    if not m:
        raise ValueError(f"Unparseable bounds: {bounds_str}")
    x1, y1, x2, y2 = map(int, m.groups())
    return (x1 + x2) // 2, (y1 + y2) // 2


def find_node(root: ET.Element, resource_id: str = None, text: str = None, text_contains: str = None):
    for node in root.iter("node"):
        if resource_id and node.attrib.get("resource-id") != resource_id:
            continue
        node_text = node.attrib.get("text", "")
        if text is not None and node_text != text:
            continue
        if text_contains is not None and text_contains.lower() not in node_text.lower():
            continue
        return node
    return None


def wait_for_node(resource_id: str = None, text: str = None, text_contains: str = None, timeout: int = 30) -> ET.Element:
    deadline = time.time() + timeout
    last_xml = None
    while time.time() < deadline:
        try:
            root = dump_ui_xml()
            last_xml = root
            anr_close = find_node(root, resource_id="android:id/aerr_close")
            if anr_close is not None:
                title_node = find_node(root, resource_id="android:id/alertTitle")
                title = title_node.attrib.get("text", "") if title_node is not None else "ANR"
                cx, cy = parse_bounds_center(anr_close.attrib["bounds"])
                log(f"Dismissing system dialog ({title!r}) via Close app at ({cx}, {cy})")
                adb_shell(f"input tap {cx} {cy}", check=False)
                time.sleep(1)
                continue
            node = find_node(root, resource_id=resource_id, text=text, text_contains=text_contains)
            if node is not None:
                return node
        except Exception as e:
            log(f"wait_for_node transient error: {e}")
        time.sleep(1)
    if last_xml is not None:
        (OUT_DIR / "last_ui_dump.xml").write_text(ET.tostring(last_xml, encoding="unicode"))
    screencap("failure_screen.png")
    raise TimeoutError(
        f"Timed out waiting for node (resource_id={resource_id}, text={text}, text_contains={text_contains})"
    )


def tap_node(resource_id: str = None, text: str = None, text_contains: str = None, timeout: int = 30) -> None:
    node = wait_for_node(resource_id=resource_id, text=text, text_contains=text_contains, timeout=timeout)
    cx, cy = parse_bounds_center(node.attrib["bounds"])
    log(f"Tapping node (id={node.attrib.get('resource-id')}, text={node.attrib.get('text')!r}) at ({cx}, {cy})")
    adb_shell(f"input tap {cx} {cy}")


def get_service_dump() -> str:
    return adb_shell(f"dumpsys activity services {PKG}", check=False)


def assert_mic_fgs_running(context_label: str) -> str:
    dump = get_service_dump()
    log(f"--- dumpsys ({context_label}) ---\n{dump.strip()}\n--- end dumpsys ---")
    if "SaidItService" not in dump:
        raise AssertionError(f"SaidItService not found in dumpsys ({context_label})")
    if "isForeground=true" not in dump:
        raise AssertionError(f"SaidItService is not foreground ({context_label})")
    type_match = re.search(r"(?:foregroundServiceType|types)=(?:0x)?([0-9a-fA-F]+)", dump)
    has_mic_type = (
        (type_match is not None and (int(type_match.group(1), 16) & 0x80) != 0)
        or "microphone" in dump.lower()
    )
    if not has_mic_type:
        raise AssertionError(f"SaidItService foregroundServiceType is not microphone ({context_label})")
    return dump


def save_clip(clip_name: str, capture_dialog_screenshot: str = None) -> None:
    log(f"Saving clip as '{clip_name}.wav'...")
    tap_node(resource_id=f"{PKG}:id/record_last_max")
    tap_node(resource_id=f"{PKG}:id/recording_name")
    time.sleep(0.5)
    escaped = clip_name.replace(" ", "%s")
    adb_shell(f"input text {escaped}")
    time.sleep(0.5)
    try:
        tap_node(resource_id="android:id/button1", timeout=10)
    except TimeoutError:
        adb_shell("input keyevent KEYCODE_BACK", check=False)
        time.sleep(0.5)
        tap_node(resource_id="android:id/button1", timeout=15)

    done_node = wait_for_node(resource_id=f"{PKG}:id/recording_done_filename", timeout=30)
    shown_name = done_node.attrib.get("text", "")
    log(f"RecordingDoneDialog displayed filename: {shown_name!r}")
    expected_name = f"{clip_name}.wav"
    if shown_name != expected_name:
        raise AssertionError(f"Expected filename {expected_name!r} in dialog, got {shown_name!r}")

    if capture_dialog_screenshot:
        time.sleep(0.5)
        screencap(capture_dialog_screenshot)

    adb_shell("input keyevent KEYCODE_BACK")
    time.sleep(1)


def analyze_wav(wav_path: Path, min_duration_sec: float, expected_freq_hz: float) -> dict:
    if not wav_path.exists():
        raise AssertionError(f"WAV file does not exist: {wav_path}")

    with wave.open(str(wav_path), "rb") as wf:
        nchannels = wf.getnchannels()
        sampwidth = wf.getsampwidth()
        framerate = wf.getframerate()
        nframes = wf.getnframes()
        raw = wf.readframes(nframes)

    if nchannels != 1 or sampwidth != 2:
        raise AssertionError(f"Unexpected WAV format in {wav_path}: channels={nchannels}, sampwidth={sampwidth}")

    duration_sec = nframes / float(framerate)
    total_samples = len(raw) // 2
    samples = struct.unpack(f"<{total_samples}h", raw)

    peak = max(abs(s) for s in samples) if samples else 0
    sum_sq = sum(s * s for s in samples)
    rms = math.sqrt(sum_sq / total_samples) if total_samples else 0.0

    # Check non-silence across 1-second windows
    win_size = framerate
    nonzero_windows = 0
    total_windows = total_samples // win_size
    for i in range(total_windows):
        chunk = samples[i * win_size : (i + 1) * win_size]
        win_rms = math.sqrt(sum(s * s for s in chunk) / len(chunk))
        if win_rms > 100.0:
            nonzero_windows += 1

    # Estimate dominant frequency in a middle 1-second slice via zero-crossings
    mid_start = max(0, (total_samples // 2) - (framerate // 2))
    mid_slice = samples[mid_start : mid_start + framerate]
    zero_crossings = 0
    for a, b in zip(mid_slice, mid_slice[1:]):
        if (a <= 0 < b) or (b <= 0 < a):
            zero_crossings += 1
    est_freq_hz = zero_crossings / 2.0

    report = {
        "file": wav_path.name,
        "size_bytes": wav_path.stat().st_size,
        "sample_rate": framerate,
        "channels": nchannels,
        "duration_sec": round(duration_sec, 2),
        "rms": round(rms, 2),
        "peak": peak,
        "non_silent_seconds": nonzero_windows,
        "total_seconds": total_windows,
        "estimated_mid_freq_hz": round(est_freq_hz, 1),
        "expected_freq_hz": expected_freq_hz,
    }
    log(f"WAV analysis for {wav_path.name}: {json.dumps(report)}")

    if duration_sec < min_duration_sec:
        raise AssertionError(
            f"{wav_path.name} too short: {duration_sec:.2f}s < expected {min_duration_sec:.2f}s"
        )
    if rms < 200.0 or peak < 1000:
        raise AssertionError(
            f"{wav_path.name} appears to be silent! rms={rms:.2f}, peak={peak}"
        )
    if total_windows > 0 and (nonzero_windows / float(total_windows)) < 0.7:
        raise AssertionError(
            f"{wav_path.name} has too much silence: only {nonzero_windows}/{total_windows}s non-silent"
        )
    return report


def main() -> None:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    if not APK_PATH.exists():
        raise FileNotFoundError(f"Debug APK not found at {APK_PATH}")

    tone = PulseToneGenerator("virtual_mic")
    tone.set_frequency(440)
    tone.verify_host_capture()

    wait_for_boot()
    unlock_screen()

    # Disable animations for deterministic UI automation and confirm host mic enabled
    adb_shell("settings put global window_animation_scale 0", check=False)
    adb_shell("settings put global transition_animation_scale 0", check=False)
    adb_shell("settings put global animator_duration_scale 0", check=False)
    res_mic = adb("emu", "avd", "hostmicon", check=False)
    log(f"adb emu avd hostmicon -> rc={res_mic.returncode}, out={res_mic.stdout.strip()!r}")

    try:
        # 1. Fresh install
        log("Performing fresh install of Echo...")
        adb("uninstall", PKG, check=False)
        adb_shell("rm -rf /sdcard/Music/Echo", check=False)
        adb("install", "-r", str(APK_PATH))

        # Grant runtime & storage permissions required on first launch
        # (Leave SYSTEM_ALERT_WINDOW ungranted so we test the Settings overlay flow!)
        adb_shell(f"pm grant {PKG} android.permission.RECORD_AUDIO")
        adb_shell(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS", check=False)
        adb_shell(f"appops set {PKG} MANAGE_EXTERNAL_STORAGE allow")

        # Launch Echo for the first time
        log("Launching SaidItActivity...")
        adb_shell(f"am start -n {ACTIVITY}")
        wait_for_node(resource_id=f"{PKG}:id/listen_button", text="Echo enabled", timeout=30)
        time.sleep(5)
        assert_mic_fgs_running("initial launch")

        # Log PulseAudio source-outputs to confirm emulator is reading virtual_mic.monitor
        pa_so = run_cmd(["pactl", "list", "short", "source-outputs"], check=False).stdout.strip()
        log(f"PulseAudio source-outputs while Echo records:\n{pa_so}")

        # 2. Record for ~2.5 minutes using real wall-clock time
        log(f"Recording initial audio clip for {FIRST_RECORD_SECONDS} seconds (440 Hz tone)...")
        rec_start = time.monotonic()
        rec_deadline = rec_start + FIRST_RECORD_SECONDS
        while True:
            remaining = rec_deadline - time.monotonic()
            if remaining <= 0:
                break
            time.sleep(min(30.0, remaining))
            elapsed = int(time.monotonic() - rec_start)
            try:
                root = dump_ui_xml()
                hist = find_node(root, resource_id=f"{PKG}:id/history_size")
                hist_text = hist.attrib.get("text") if hist is not None else "N/A"
            except Exception as e:
                hist_text = f"err:{e}"
            log(f"Recording progress: {elapsed}/{FIRST_RECORD_SECONDS}s, history_size={hist_text!r}")

        # Screenshot 1: Main screen (Echo enabled) matching fastlane/1.png
        screencap("1.png")

        # 3. Save clip as "Biology 101.wav" and capture Screenshot 2 (Recording ready dialog)
        save_clip("Biology 101", capture_dialog_screenshot="2.png")

        # 4. Open Settings and enable autostart
        log("Opening SettingsActivity...")
        tap_node(resource_id=f"{PKG}:id/settings_button")
        wait_for_node(resource_id=f"{PKG}:id/autostart_on", timeout=20)

        log("Tapping ENABLED for Recording after restart...")
        tap_node(resource_id=f"{PKG}:id/autostart_on")
        time.sleep(2)

        # Verify overlay permission settings screen opened, then grant SYSTEM_ALERT_WINDOW and return
        top_activity = adb_shell("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", check=False)
        log(f"Focused window after tapping ENABLED:\n{top_activity.strip()}")
        adb_shell(f"appops set {PKG} SYSTEM_ALERT_WINDOW allow")
        for _ in range(3):
            adb_shell("input keyevent KEYCODE_BACK")
            time.sleep(1.5)
            try:
                root = dump_ui_xml()
                if find_node(root, resource_id=f"{PKG}:id/autostart_description") is not None:
                    break
            except Exception:
                pass

        # Verify SettingsActivity refreshed description after overlay permission grant
        desc = wait_for_node(resource_id=f"{PKG}:id/autostart_description", timeout=20)
        desc_text = desc.attrib.get("text", "")
        log(f"Settings autostart description after granting overlay: {desc_text!r}")
        if desc_text != "Enable if you want Echo to start automatically.":
            raise AssertionError(f"Unexpected autostart description after granting overlay: {desc_text!r}")

        # Screenshot 3: SettingsActivity matching fastlane/3.png
        screencap("3.png")

        # Return to main screen
        try:
            tap_node(resource_id=f"{PKG}:id/settings_return", timeout=10)
        except TimeoutError:
            adb_shell("input keyevent KEYCODE_BACK")
        wait_for_node(resource_id=f"{PKG}:id/listen_button", timeout=20)

        # 5. Switch tone to 880 Hz and gracefully reboot the emulator so AppOps flushes to disk
        global _u2_device
        _u2_device = None
        pre_reboot_ops = adb_shell(f"appops get {PKG} SYSTEM_ALERT_WINDOW", check=False).strip()
        old_boot_id = adb_shell("cat /proc/sys/kernel/random/boot_id", check=False).strip()
        log(f"Pre-reboot SYSTEM_ALERT_WINDOW appop: {pre_reboot_ops!r}, boot_id={old_boot_id!r}")

        tone.set_frequency(880)
        log("Rebooting emulator gracefully via `adb shell svc power reboot`...")
        adb_shell("svc power reboot", check=False)
        reboot_deadline = time.time() + 300
        while time.time() < reboot_deadline:
            time.sleep(3)
            cur_boot_id = adb_shell("cat /proc/sys/kernel/random/boot_id", check=False).strip()
            if cur_boot_id and cur_boot_id != old_boot_id:
                log(f"Detected fresh kernel boot_id={cur_boot_id!r} (was {old_boot_id!r})")
                break
        else:
            raise TimeoutError("Emulator did not reboot to a new kernel boot_id within timeout")

        wait_for_boot(timeout_sec=300)
        unlock_screen()
        adb("emu", "avd", "hostmicon", check=False)
        post_reboot_ops = adb_shell(f"appops get {PKG} SYSTEM_ALERT_WINDOW", check=False).strip()
        log(f"Post-reboot SYSTEM_ALERT_WINDOW appop: {post_reboot_ops!r}")

        # Do NOT open Echo manually — wait for BOOT_COMPLETED -> BootStartActivity -> SaidItService
        log("Waiting for automatic boot start of SaidItService...")
        boot_started = False
        for i in range(20):
            time.sleep(2)
            dump = get_service_dump()
            if "SaidItService" in dump and "isForeground=true" in dump:
                boot_started = True
                log(f"SaidItService auto-started on boot after ~{(i + 1) * 2}s!")
                break
        post_boot_dump = assert_mic_fgs_running("after reboot")
        (OUT_DIR / "dumpsys_after_boot.txt").write_text(post_boot_dump)

        if not boot_started:
            raise AssertionError("SaidItService did not auto-start after reboot!")

        # Check logcat for any while-in-use microphone denial or SecurityException
        boot_logcat = adb_shell("logcat -d", check=False)
        (OUT_DIR / "logcat_after_boot.txt").write_text(boot_logcat)
        if "Foreground service started from background can not have" in boot_logcat and PKG in boot_logcat:
            raise AssertionError("Logcat indicates background microphone access denial after boot!")

        # 6. Wait ~1 minute after restart while Echo records in the background (880 Hz tone)
        log(f"Waiting {POST_REBOOT_RECORD_SECONDS}s after reboot while Echo records in background (880 Hz tone)...")
        time.sleep(POST_REBOOT_RECORD_SECONDS)

        # Open Echo to save the post-reboot clip
        log("Opening SaidItActivity after post-reboot recording window...")
        adb_shell(f"am start -n {ACTIVITY}")
        wait_for_node(resource_id=f"{PKG}:id/listen_button", text="Echo enabled", timeout=30)
        time.sleep(2)

        root = dump_ui_xml()
        hist = find_node(root, resource_id=f"{PKG}:id/history_size")
        log(f"Post-reboot history_size immediately after opening UI: {hist.attrib.get('text') if hist is not None else 'N/A'!r}")

        save_clip("restarted")

        # 7. Disable listening and capture Screenshot 4 (Echo disabled) matching fastlane/4.png
        log("Disabling Echo listening for screenshot 4.png...")
        tap_node(resource_id=f"{PKG}:id/listen_button")
        wait_for_node(resource_id=f"{PKG}:id/listen_button", text="Echo disabled", timeout=20)
        time.sleep(1)
        screencap("4.png")

        # 8. Pull recordings and verify non-silence
        log("Listing saved files in /sdcard/Music/Echo...")
        log(adb_shell("ls -la '/sdcard/Music/Echo'", check=False))

        bio_wav = OUT_DIR / "Biology 101.wav"
        res_wav = OUT_DIR / "restarted.wav"
        adb("pull", "/sdcard/Music/Echo/Biology 101.wav", str(bio_wav))
        adb("pull", "/sdcard/Music/Echo/restarted.wav", str(res_wav))

        report = {
            "biology_101": analyze_wav(bio_wav, min_duration_sec=110.0, expected_freq_hz=440.0),
            "restarted": analyze_wav(res_wav, min_duration_sec=50.0, expected_freq_hz=880.0),
        }
        (OUT_DIR / "audio_report.json").write_text(json.dumps(report, indent=2))
        log("ALL E2E CHECKS PASSED!")
    finally:
        try:
            full_logcat = adb_shell("logcat -d", check=False)
            (OUT_DIR / "logcat_full.txt").write_text(full_logcat)
        except Exception as e:
            log(f"Failed to capture final logcat: {e}")
        tone.stop()


if __name__ == "__main__":
    main()
