#!/usr/bin/env python3
"""
Passive CAN capture for the CANable Pro (candleLight / gs_usb firmware) on macOS.

The adapter is put into the CAN controller's hardware LISTEN_ONLY mode, so it
never drives the bus: no frames, no ACK bits, no error frames. This script
never transmits, and blocks send() as an extra safeguard.

Why this does not use GsUsb.start() by default:
  The gs_usb library's start() calls detach_kernel_driver(), which raises
  "Access denied" on macOS. It also does a USB reset. Here we do the same
  setup steps by hand, without the detach and the reset:
    1. set the USB configuration and claim interface 0
    2. send HOST_FORMAT (as the Linux driver does) and set the bitrate
    3. send MODE=START with LISTEN_ONLY
  Frames are read straight from the bulk IN endpoint, and any USB error other
  than a plain timeout is printed (the library's read() hides all errors).

Run it inside the venv:
  source ~/can-env/bin/activate
  python can_capture.py                       # 500 kbit/s, 30 s
  python can_capture.py --bitrate 250000 --seconds 60
  python can_capture.py --scan                # try every bitrate, 5 s each
  python can_capture.py --library-start       # cross-check: library start()/read(), detach skipped
  python can_capture.py --quiet               # summary only

Every frame is also written to a candump-style log file in the captures/
folder next to this script (whatever folder you run it from),
which SavvyCAN, can-utils and python-can can read.
"""

import argparse
import re
import os
import struct
import sys
import time
from collections import Counter
from datetime import datetime

import usb.core
import usb.util
from gs_usb.gs_usb import GsUsb, GS_CAN_MODE_START, _GS_USB_BREQ_MODE, _GS_USB_BREQ_HOST_FORMAT
from gs_usb.gs_usb_frame import GsUsbFrame, GS_USB_NONE_ECHO_ID
from gs_usb.gs_usb_structures import DeviceMode
from gs_usb.constants import (
    GS_CAN_MODE_LISTEN_ONLY,
    GS_CAN_MODE_HW_TIMESTAMP,
    CAN_EFF_FLAG,
    CAN_RTR_FLAG,
    CAN_ERR_FLAG,
    CAN_EFF_MASK,
    CAN_SFF_MASK,
)

VID = 0x1D50
PID = 0x606F
INTERFACE = 0          # interface 1 is the firmware-upgrade (DFU) interface: never touch it
EP_IN_DEFAULT = 0x81
READ_SIZE = 64         # read a whole USB packet; the frame length tells us the format
SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
SCAN_BITRATES = [500000, 250000, 125000, 1000000, 100000, 83333, 50000]

USBTimeout = getattr(usb.core, "USBTimeoutError", None)


def is_timeout(e):
    return (USBTimeout is not None and isinstance(e, USBTimeout)) \
        or e.errno in (60, 110) or "timed out" in str(e).lower()


def find_canable():
    for d in GsUsb.scan():
        if d.gs_usb.idVendor == VID and d.gs_usb.idProduct == PID:
            return d
    return None


def find_in_endpoint(usb_dev):
    try:
        intf = usb_dev.get_active_configuration()[(INTERFACE, 0)]
        for ep in intf:
            if usb.util.endpoint_direction(ep.bEndpointAddress) == usb.util.ENDPOINT_IN:
                return ep.bEndpointAddress
    except Exception:
        pass
    return EP_IN_DEFAULT


def usb_setup(dev):
    usb_dev = dev.gs_usb
    try:
        usb_dev.set_configuration()
    except usb.core.USBError as e:
        print(f"Note: set_configuration: {e}")
    usb.util.claim_interface(usb_dev, INTERFACE)


def print_device_info(dev):
    cap = dev.device_capability
    print(f"Feature bitfield: 0x{cap.feature:08X}   CAN clock: {cap.fclk_can} Hz")
    try:
        info = dev.device_info
        print(f"Firmware: {info.fw_version}   Hardware: {info.hw_version}   Channels: {info.icount + 1}")
    except Exception as e:  # diagnostics only
        print(f"Note: could not read device info: {e}")


def start_listen_only(dev, bitrate):
    """Configure the adapter and start it in hardware LISTEN_ONLY mode."""
    usb_dev = dev.gs_usb

    dev.stop()  # MODE=RESET: off the bus before changing the bit timing

    feature = dev.device_capability.feature
    if not (feature & GS_CAN_MODE_LISTEN_ONLY):
        raise RuntimeError("Adapter does not support LISTEN_ONLY. Refusing to start.")

    # HOST_FORMAT tells the firmware our byte order. The Linux driver always sends it.
    try:
        usb_dev.ctrl_transfer(0x41, _GS_USB_BREQ_HOST_FORMAT, 1, INTERFACE, struct.pack("<I", 0x0000BEEF))
    except usb.core.USBError as e:
        print(f"Note: HOST_FORMAT not accepted: {e}")

    if not dev.set_bitrate(bitrate):
        raise RuntimeError(f"Bitrate {bitrate} is not supported by gs_usb.set_bitrate()")

    flags = GS_CAN_MODE_LISTEN_ONLY
    if feature & GS_CAN_MODE_HW_TIMESTAMP:
        flags |= GS_CAN_MODE_HW_TIMESTAMP
    if not (flags & GS_CAN_MODE_LISTEN_ONLY):
        raise RuntimeError("Internal error: LISTEN_ONLY flag missing. Refusing to start.")

    payload = DeviceMode(GS_CAN_MODE_START, flags).pack()
    written = usb_dev.ctrl_transfer(0x41, _GS_USB_BREQ_MODE, 0, 0, payload)
    if written != len(payload):
        raise RuntimeError(f"MODE request not fully accepted ({written}/{len(payload)} bytes)")

    dev.device_flags = flags
    return flags


def start_with_library(dev, bitrate):
    """Cross-check path: the library's own start(), with only the macOS detach skipped."""
    if not (dev.device_capability.feature & GS_CAN_MODE_LISTEN_ONLY):
        raise RuntimeError("Adapter does not support LISTEN_ONLY. Refusing to start.")
    if not dev.set_bitrate(bitrate):
        raise RuntimeError(f"Bitrate {bitrate} is not supported")
    dev.gs_usb.is_kernel_driver_active = lambda i: False   # skip detach_kernel_driver on macOS
    dev.start(GS_CAN_MODE_LISTEN_ONLY)
    if not (dev.device_flags & GS_CAN_MODE_LISTEN_ONLY):
        dev.stop()
        raise RuntimeError("LISTEN_ONLY flag was dropped. Stopped the adapter.")
    return dev.device_flags


def block_transmit(dev):
    def _no_send(*_args, **_kwargs):
        raise RuntimeError("Transmit is disabled in this passive capture script")
    dev.send = _no_send


def shutdown(dev):
    try:
        dev.stop()
    finally:
        try:
            usb.util.release_interface(dev.gs_usb, INTERFACE)
        except Exception:
            pass
        usb.util.dispose_resources(dev.gs_usb)


def parse_packet(data):
    """Return (echo_id, can_id, dlc, flags, payload, hw_ts), or None if the length is unexpected."""
    data = bytes(data)
    if len(data) < 20:
        return None
    echo_id, can_id, dlc, _ch, flags, _res = struct.unpack_from("<2I4B", data)
    hw_ts = struct.unpack_from("<I", data, 20)[0] if len(data) >= 24 else None
    return echo_id, can_id, dlc, flags, data[12:20], hw_ts


def capture(dev, bitrate, seconds, log_path, quiet, use_library):
    """Run one capture at one bitrate. Returns a stats dict."""
    stats = {"frames": 0, "errors": 0, "usb_packets": 0, "usb_errors": 0, "odd": 0, "echo": 0, "ids": Counter()}

    flags = start_with_library(dev, bitrate) if use_library else start_listen_only(dev, bitrate)
    block_transmit(dev)
    ep_in = find_in_endpoint(dev.gs_usb)

    print(f"\nBitrate: {bitrate} bit/s   mode flags: 0x{flags:02X} (LISTEN_ONLY"
          f"{' + HW_TIMESTAMP' if flags & GS_CAN_MODE_HW_TIMESTAMP else ''})"
          f"   start: {'library' if use_library else 'manual'}   IN endpoint: 0x{ep_in:02X}")
    print(f"Logging to: {log_path}")
    print(f"Capturing for {seconds:g} s. Ctrl+C to stop early. Nothing is transmitted.")

    frame = GsUsbFrame()
    deadline = time.monotonic() + seconds
    with open(log_path, "w") as log:
        while time.monotonic() < deadline:
            if use_library:
                if not dev.read(frame, timeout_ms=500):
                    continue
                stats["usb_packets"] += 1
                pkt = (frame.echo_id, frame.can_id, frame.can_dlc, frame.flags, bytes(frame.data),
                       frame.timestamp_us if flags & GS_CAN_MODE_HW_TIMESTAMP else None)
            else:
                try:
                    raw = dev.gs_usb.read(ep_in, READ_SIZE, 500)
                except usb.core.USBError as e:
                    if is_timeout(e):
                        continue
                    stats["usb_errors"] += 1
                    if stats["usb_errors"] <= 5:
                        print(f"USB read error: {e!r}")
                    time.sleep(0.1)
                    continue
                stats["usb_packets"] += 1
                pkt = parse_packet(raw)
                if pkt is None:
                    stats["odd"] += 1
                    if stats["odd"] <= 5:
                        print(f"Unexpected USB packet ({len(raw)} bytes): {bytes(raw).hex(' ')}")
                    continue

            echo_id, can_id, dlc, _fflags, payload, hw_ts = pkt
            host_ts = time.time()

            if echo_id != GS_USB_NONE_ECHO_ID:
                stats["echo"] += 1
                print(f"WARNING: TX echo received (echo_id={echo_id}). This should not happen in LISTEN_ONLY.")
                continue

            if can_id & CAN_ERR_FLAG:
                stats["errors"] += 1
                if not quiet and stats["errors"] <= 20:
                    print(f"ERROR FRAME  id=0x{can_id:08X} data={payload.hex(' ').upper()}")
                continue

            stats["frames"] += 1
            ext = bool(can_id & CAN_EFF_FLAG)
            arb_id = can_id & (CAN_EFF_MASK if ext else CAN_SFF_MASK)
            dlc = min(dlc, 8)
            data = payload[:dlc]
            stats["ids"][arb_id] += 1

            id_txt = f"{arb_id:08X}" if ext else f"{arb_id:03X}"
            if can_id & CAN_RTR_FLAG:
                log.write(f"({host_ts:.6f}) can0 {id_txt}#R\n")
            else:
                log.write(f"({host_ts:.6f}) can0 {id_txt}#{data.hex().upper()}\n")

            if not quiet:
                hw = f" t_hw={hw_ts}us" if hw_ts is not None else ""
                print(f"ID=0x{id_txt} DLC={dlc} DATA=[{data.hex(' ').upper()}]{hw}")

    dev.stop()
    return stats


def print_stats(stats):
    print(f"Frames: {stats['frames']}   error frames: {stats['errors']}   unique IDs: {len(stats['ids'])}   "
          f"USB packets: {stats['usb_packets']}   USB errors: {stats['usb_errors']}   "
          f"odd packets: {stats['odd']}   TX echoes: {stats['echo']}")


def main():
    ap = argparse.ArgumentParser(description="Passive (LISTEN_ONLY) CAN capture with CANable Pro")
    ap.add_argument("--bitrate", type=int, default=500000, help="CAN bitrate in bit/s (default 500000)")
    ap.add_argument("--seconds", type=float, default=None,
                    help="capture duration (default 30, or 5 per bitrate with --scan)")
    ap.add_argument("--scan", action="store_true", help=f"try each bitrate in turn: {SCAN_BITRATES}")
    ap.add_argument("--library-start", action="store_true",
                    help="cross-check: use gs_usb's own start()/read() with only the detach skipped")
    ap.add_argument("--outdir", default=os.path.join(SCRIPT_DIR, "captures"),
                    help="folder for log files (default: captures/ next to this script)")
    ap.add_argument("--quiet", action="store_true", help="don't print each frame, only the summary")
    ap.add_argument("--label", default="",
                    help="scenario name added to the log file name, e.g. 02_steer_sweep")
    args = ap.parse_args()
    label = re.sub(r"[^A-Za-z0-9_-]+", "_", args.label).strip("_")

    seconds = args.seconds if args.seconds is not None else (5 if args.scan else 30)
    bitrates = SCAN_BITRATES if args.scan else [args.bitrate]

    dev = find_canable()
    if dev is None:
        sys.exit("CANable not found. Check the USB cable, and that no other program (e.g. SavvyCAN) has it open.")
    print("CANable found:", dev)

    os.makedirs(args.outdir, exist_ok=True)
    stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
    results = []

    try:
        if not args.library_start:
            usb_setup(dev)
        print_device_info(dev)
        for br in bitrates:
            log_path = os.path.join(args.outdir, f"can_{stamp}_{br // 1000}k{'_' + label if label else ''}.log")
            stats = capture(dev, br, seconds, log_path, args.quiet or args.scan, args.library_start)
            print_stats(stats)
            results.append((br, stats))
    except KeyboardInterrupt:
        print("\nCapture interrupted")
    finally:
        shutdown(dev)
        print("CAN controller stopped")

    if args.scan:
        print("\nScan summary:")
        for br, s in results:
            print(f"  {br:>8} bit/s: frames={s['frames']:<6} error frames={s['errors']:<5} USB errors={s['usb_errors']}")

    for br, s in results:
        if s["ids"]:
            print(f"\nTop IDs at {br} bit/s:")
            for arb_id, n in s["ids"].most_common(30):
                print(f"  0x{arb_id:03X}: {n}")

    if results and not any(s["frames"] for _, s in results):
        if any(s["usb_errors"] or s["odd"] for _, s in results):
            print("\nNo frames, and there were USB read problems (above). Paste this output so we can fix the script.")
        elif any(s["errors"] for _, s in results):
            print("\nOnly error frames: the bus is there but the bitrate is wrong. Try --scan.")
        else:
            print("\nNo frames and no errors: the adapter is not seeing any bus activity.\n"
                  "Check the wiring with a multimeter and the ignition (position II).\n"
                  "Do NOT switch to normal mode to test.")


if __name__ == "__main__":
    main()
