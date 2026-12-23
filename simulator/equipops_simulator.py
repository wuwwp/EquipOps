#!/usr/bin/env python3
"""EquipOps 第二阶段模拟空压机 MQTT 遥测发布器（零第三方依赖）。

内置最小 MQTT 3.1.1 客户端：CONNECT/CONNACK、PUBLISH(QoS1)/PUBACK、
PINGREQ/PINGRESP、clean session。数据全部是演示用模拟值，不是真实设备采集。

用法：
  python3 simulator/equipops_simulator.py --host 127.0.0.1 --port 1883 \
      --device CP-01-001 --interval 2 --scenario cycle

场景：normal / overheat / low-pressure / vibration / cycle
      cycle = 正常 -> 温度高 -> 恢复正常 -> 压力低 -> 恢复正常 -> 振动异常 -> 恢复正常（循环）
"""

from __future__ import annotations

import argparse
import json
import math
import random
import select
import socket
import struct
import sys
import time
import uuid
from datetime import datetime

PROTOCOL_NAME = b"MQTT"
PROTOCOL_LEVEL = 4
CONNECT_FLAGS_CLEAN_SESSION = 0x02
PACKET_CONNECT = 0x10
PACKET_CONNACK = 0x20
PACKET_PUBLISH_QOS1 = 0x32
PACKET_PUBACK = 0x40
PACKET_PINGREQ = 0xC0
PACKET_PINGRESP = 0xD0


class MqttError(Exception):
    """MQTT 连接或协议错误，由外层重连循环处理。"""


def _encode_remaining_length(length: int) -> bytes:
    out = bytearray()
    while True:
        digit = length % 128
        length //= 128
        if length > 0:
            digit |= 0x80
        out.append(digit)
        if length == 0:
            return bytes(out)


def _encode_string(value: str) -> bytes:
    raw = value.encode("utf-8")
    if len(raw) > 65535:
        raise ValueError("string too long for MQTT")
    return struct.pack("!H", len(raw)) + raw


class MinimalMqttClient:
    """只实现遥测发布所需的最小 MQTT 3.1.1 QoS1 客户端。"""

    def __init__(self, host: str, port: int, client_id: str, keepalive: int = 60,
                 connect_timeout: float = 5.0):
        self.host = host
        self.port = port
        self.client_id = client_id
        self.keepalive = keepalive
        self.connect_timeout = connect_timeout
        self.sock: socket.socket | None = None
        self.next_packet_id = 1

    def connect(self) -> None:
        self.close()
        sock = socket.create_connection((self.host, self.port), timeout=self.connect_timeout)
        sock.settimeout(self.connect_timeout)
        self.sock = sock
        variable_header = (
            _encode_string(PROTOCOL_NAME.decode("ascii"))
            + struct.pack("!BBH", PROTOCOL_LEVEL, CONNECT_FLAGS_CLEAN_SESSION, self.keepalive)
        )
        payload = _encode_string(self.client_id)
        self._send_packet(PACKET_CONNECT, variable_header + payload)
        header = self._read_exact(2)
        packet_type = header[0] & 0xF0
        if packet_type != PACKET_CONNACK:
            raise MqttError(f"expected CONNACK, got packet type 0x{header[0]:02x}")
        length = self._decode_remaining_length(first_byte=header[1])
        body = self._read_exact(length) if length else b""
        if len(body) < 2 or body[1] != 0:
            code = body[1] if len(body) >= 2 else -1
            raise MqttError(f"CONNACK refused, return code={code}")
        sock.settimeout(None)

    def close(self) -> None:
        if self.sock is not None:
            try:
                self.sock.close()
            except OSError:
                pass
            self.sock = None

    def _read_exact(self, count: int) -> bytes:
        if self.sock is None:
            raise MqttError("not connected")
        chunks = bytearray()
        deadline = time.monotonic() + self.connect_timeout
        while len(chunks) < count:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise MqttError("timed out waiting for broker response")
            readable, _, _ = select.select([self.sock], [], [], remaining)
            if not readable:
                raise MqttError("timed out waiting for broker response")
            try:
                data = self.sock.recv(count - len(chunks))
            except OSError as exc:
                raise MqttError(f"receive failed: {exc}") from exc
            if not data:
                raise MqttError("broker closed connection")
            chunks.extend(data)
        return bytes(chunks)

    def _decode_remaining_length(self, first_byte: int) -> int:
        multiplier = 1
        value = first_byte & 0x7F
        digits = 0
        while first_byte & 0x80:
            digits += 1
            if digits > 3:
                raise MqttError("malformed remaining length")
            byte = self._read_exact(1)[0]
            value += (byte & 0x7F) * (128 ** digits)
            first_byte = byte
        return value

    def _send_packet(self, first_byte: int, body: bytes) -> None:
        if self.sock is None:
            raise MqttError("not connected")
        try:
            self.sock.sendall(bytes([first_byte]) + _encode_remaining_length(len(body)) + body)
        except OSError as exc:
            raise MqttError(f"send failed: {exc}") from exc

    def _next_id(self) -> int:
        packet_id = self.next_packet_id
        self.next_packet_id = 1 if self.next_packet_id >= 65535 else self.next_packet_id + 1
        return packet_id

    def publish_qos1(self, topic: str, payload: bytes) -> None:
        packet_id = self._next_id()
        body = _encode_string(topic) + struct.pack("!H", packet_id) + payload
        self._send_packet(PACKET_PUBLISH_QOS1, body)
        # 等待对应 PUBACK；期间丢弃无关的 PINGRESP 等帧。
        while True:
            first = self._read_exact(1)[0]
            first_length_byte = self._read_exact(1)[0]
            remaining = self._decode_remaining_length(first_length_byte)
            packet_body = self._read_exact(remaining) if remaining else b""
            packet_type = first & 0xF0
            if packet_type == PACKET_PUBACK:
                if len(packet_body) < 2:
                    raise MqttError("malformed PUBACK")
                acked_id = struct.unpack("!H", packet_body[:2])[0]
                if acked_id == packet_id:
                    return
            elif packet_type == PACKET_PINGRESP:
                continue
            else:
                raise MqttError(f"unexpected packet type 0x{first:02x} while waiting PUBACK")

    def ping(self) -> None:
        self._send_packet(PACKET_PINGREQ, b"")
        # 不阻塞等 PINGRESP：下一次 publish_qos1 等待 PUBACK 时会一并读取并跳过。


# 场景定义：每个阶段 (名称, 样本数, 生成函数)
def _sample_normal(rng: random.Random) -> dict:
    return {
        "temperature_c": round(rng.uniform(78.0, 88.5), 2),
        "discharge_pressure_mpa": round(rng.uniform(0.72, 0.85), 2),
        "vibration_mm_s": round(rng.uniform(2.2, 3.8), 2),
        "current_a": round(rng.uniform(28.0, 34.0), 2),
        "run_status": "running",
    }


def _sample_overheat(rng: random.Random) -> dict:
    return {
        "temperature_c": round(rng.uniform(102.0, 110.5), 2),
        "discharge_pressure_mpa": round(rng.uniform(0.78, 0.86), 2),
        "vibration_mm_s": round(rng.uniform(3.0, 4.5), 2),
        "current_a": round(rng.uniform(36.0, 41.0), 2),
        "run_status": "fault",
    }


def _sample_low_pressure(rng: random.Random) -> dict:
    return {
        "temperature_c": round(rng.uniform(82.0, 90.0), 2),
        "discharge_pressure_mpa": round(rng.uniform(0.42, 0.52), 2),
        "vibration_mm_s": round(rng.uniform(3.0, 4.2), 2),
        "current_a": round(rng.uniform(32.0, 38.0), 2),
        "run_status": "fault",
    }


def _sample_vibration(rng: random.Random) -> dict:
    return {
        "temperature_c": round(rng.uniform(84.0, 92.0), 2),
        "discharge_pressure_mpa": round(rng.uniform(0.74, 0.84), 2),
        "vibration_mm_s": round(rng.uniform(7.8, 9.2), 2),
        "current_a": round(rng.uniform(34.0, 40.0), 2),
        "run_status": "fault",
    }


def build_phases(scenario: str) -> list[tuple[str, int, callable]]:
    if scenario == "normal":
        return [("normal", 1000000, _sample_normal)]
    if scenario == "overheat":
        return [("overheat", 1000000, _sample_overheat)]
    if scenario == "low-pressure":
        return [("low-pressure", 1000000, _sample_low_pressure)]
    if scenario == "vibration":
        return [("vibration", 1000000, _sample_vibration)]
    if scenario == "cycle":
        return [
            ("normal", 6, _sample_normal),
            ("overheat", 5, _sample_overheat),
            ("normal", 8, _sample_normal),
            ("low-pressure", 5, _sample_low_pressure),
            ("normal", 8, _sample_normal),
            ("vibration", 5, _sample_vibration),
            ("normal", 8, _sample_normal),
        ]
    raise ValueError(f"unknown scenario: {scenario}")


def build_payload(device_code: str, sample: dict, source_event_id: str | None = None) -> dict:
    return {
        "source_event_id": source_event_id or str(uuid.uuid4()),
        "device_code": device_code,
        "occurred_at": datetime.now().astimezone().isoformat(timespec="milliseconds"),
        "temperature_c": sample["temperature_c"],
        "discharge_pressure_mpa": sample["discharge_pressure_mpa"],
        "vibration_mm_s": sample["vibration_mm_s"],
        "current_a": sample["current_a"],
        "run_status": sample["run_status"],
    }


def publish_with_retry(host: str, port: int, client_id: str, topic: str, payload: dict,
                       state: dict) -> None:
    raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    while True:
        try:
            if state["client"] is None:
                client = MinimalMqttClient(host, port, client_id)
                client.connect()
                state["client"] = client
                state["last_send"] = time.monotonic()
                print(f"[mqtt] connected {host}:{port} client_id={client_id}", flush=True)
            client = state["client"]
            if time.monotonic() - state["last_send"] > 30:
                client.ping()
            client.publish_qos1(topic, raw)
            state["last_send"] = time.monotonic()
            return
        except (MqttError, OSError) as exc:
            print(f"[mqtt] publish failed ({exc}); reconnecting...", flush=True)
            if state["client"] is not None:
                state["client"].close()
                state["client"] = None
            time.sleep(state["backoff"])
            state["backoff"] = min(state["backoff"] * 2, 10.0)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="EquipOps 模拟空压机 MQTT 遥测发布器（演示数据）")
    parser.add_argument("--host", default="127.0.0.1", help="MQTT broker host")
    parser.add_argument("--port", type=int, default=1883, help="MQTT broker port")
    parser.add_argument("--device", default="CP-01-001", help="equipment.asset_code，如 CP-01-001")
    parser.add_argument("--interval", type=float, default=2.0, help="发布间隔秒数")
    parser.add_argument("--scenario", default="normal",
                        choices=["normal", "overheat", "low-pressure", "vibration", "cycle"])
    parser.add_argument("--duplicate-first", action="store_true",
                        help="首条消息使用同一 source_event_id 连续发送两次，演示服务端幂等去重")
    parser.add_argument("--count", type=int, default=0, help="发送 N 条后退出；0 表示一直发送")
    args = parser.parse_args(argv)
    if args.interval <= 0:
        parser.error("--interval must be > 0")
    if not math.isfinite(args.interval):
        parser.error("--interval must be finite")

    client_id = f"equipops-sim-{args.device}-{uuid.uuid4().hex[:8]}"
    topic = f"equipops/telemetry/{args.device}"
    rng = random.Random()
    phases = build_phases(args.scenario)
    state = {"client": None, "last_send": time.monotonic(), "backoff": 1.0}
    sent = 0
    duplicate_pending = args.duplicate_first

    try:
        while args.count <= 0 or sent < args.count:
            for phase_name, phase_count, sample_fn in phases:
                for _ in range(phase_count):
                    if args.count > 0 and sent >= args.count:
                        return 0
                    payload = build_payload(args.device, sample_fn(rng))
                    raw_text = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
                    publish_with_retry(args.host, args.port, client_id, topic, payload, state)
                    state["backoff"] = 1.0
                    print(f"[sim] {payload['occurred_at']} phase={phase_name} "
                          f"temp={payload['temperature_c']} pressure={payload['discharge_pressure_mpa']} "
                          f"vib={payload['vibration_mm_s']} current={payload['current_a']} "
                          f"status={payload['run_status']} id={payload['source_event_id']}", flush=True)
                    if duplicate_pending:
                        publish_with_retry(args.host, args.port, client_id, topic, payload, state)
                        print(f"[sim] duplicate published same source_event_id "
                              f"(len={len(raw_text)}) for dedup demo", flush=True)
                        duplicate_pending = False
                    sent += 1
                    time.sleep(args.interval)
    except KeyboardInterrupt:
        print("\n[sim] stopped by user", flush=True)
    finally:
        if state["client"] is not None:
            state["client"].close()
    return 0


if __name__ == "__main__":
    sys.exit(main())