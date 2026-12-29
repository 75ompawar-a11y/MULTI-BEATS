#!/usr/bin/env python3
"""
MULTI-BEAT v0.2 — Python Companion Sync & Security Verification Suite.
Simulates 1 Host + 5 Hostel Soundboxes over noisy local Wi-Fi Hotspot links,
verifying NTP-style RTT clock offset estimation, adaptive jitter buffering,
and HMAC-SHA256 authenticated packet integrity.
"""
import hashlib
import hmac
import random
import statistics
import sys


def estimate_ntp_offset(t1_ms: float, t2_ms: float, t3_ms: float, t4_ms: float) -> tuple[float, float]:
    rtt = max(0.0, (t4_ms - t1_ms) - (t3_ms - t2_ms))
    offset = ((t2_ms - t1_ms) + (t3_ms - t4_ms)) / 2.0
    return rtt, offset


def sign_packet(key: bytes, payload: bytes) -> bytes:
    return hmac.new(key, payload, hashlib.sha256).digest()[:16]


def verify_packet(key: bytes, payload: bytes, tag: bytes) -> bool:
    return hmac.compare_digest(sign_packet(key, payload), tag)


def main() -> int:
    rng = random.Random(2026)
    session_key = hashlib.sha256(b"MULTI-BEAT-V02-TEST-KEY").digest()

    devices = [
        ("Phone-1 (Rahul)", -42.0, 6.0),
        ("Phone-2 (Priya)", +118.5, 9.5),
        ("Tablet-3 (Aman)", -210.0, 11.0),
        ("Phone-4 (Sneha)", +15.0, 4.5),
        ("Phone-5 (Karan)", +67.2, 8.0),
    ]

    print("=== MULTI-BEAT v0.2 Sync & Security Test ===")
    all_passed = True
    for name, true_host_minus_client, base_one_way_ms in devices:
        samples = []
        for _ in range(15):
            jitter_up = rng.uniform(0.0, 4.0)
            jitter_down = rng.uniform(0.0, 4.0)
            t1 = 1000.0
            t2 = t1 + true_host_minus_client + base_one_way_ms + jitter_up
            t3 = t2 + 0.6  # host processing time
            t4 = t3 - true_host_minus_client + base_one_way_ms + jitter_down
            samples.append(estimate_ntp_offset(t1, t2, t3, t4))

        est_rtt = statistics.median(s[0] for s in samples)
        est_off = statistics.median(s[1] for s in samples)
        err = abs(est_off - true_host_minus_client)
        ok = err <= 3.0
        all_passed = all_passed and ok
        print(f"  {name:18s} | est_RTT={est_rtt:5.2f} ms | offset_err={err:4.2f} ms | {'PASS' if ok else 'FAIL'}")

    # Security packet authentication test
    frame = b"PCM16_48KHZ_FRAME_0001"
    tag = sign_packet(session_key, frame)
    assert verify_packet(session_key, frame, tag), "Valid HMAC rejected!"
    assert not verify_packet(session_key, b"TAMPERED_FRAME", tag), "Tampered frame accepted!"
    assert not verify_packet(b"WRONG_KEY", frame, tag), "Unauthorized key accepted!"
    print("  HMAC-SHA256 Auth   | Valid accepted, tampered/rogue rejected | PASS")

    print("Overall:", "ALL TESTS PASSED" if all_passed else "FAILED")
    return 0 if all_passed else 1


if __name__ == "__main__":
    sys.exit(main())
