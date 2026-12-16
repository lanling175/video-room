#!/usr/bin/env python3
"""Create synthetic VP8/Opus/UTF-8 Matroska media without downloads or FFmpeg.

Requires the existing Pillow WebP encoder and libopus. The app and Gradle tests
have no Python dependency. Outputs are intentionally small, SDR, and not Dolby.
"""
import argparse
import ctypes as C
from io import BytesIO
import hashlib
import json
import math
from pathlib import Path
import struct
from PIL import Image, ImageDraw


def size_vint(value):
    for width in range(1, 9):
        if value < (1 << (7 * width)) - 1:
            return (value | (1 << (7 * width))).to_bytes(width, "big")
    raise ValueError("Element too large")


def element(tag, payload):
    raw_tag = bytes.fromhex(tag)
    return raw_tag + size_vint(len(payload)) + payload


def uint(tag, value, width=None):
    return element(tag, value.to_bytes(width or max(1, (value.bit_length() + 7) // 8), "big"))


def text(tag, value):
    return element(tag, value.encode("utf-8"))


def double(tag, value):
    return element(tag, struct.pack(">d", value))


def track(number, kind, name, language, codec, extra=b"", default=False):
    return element("AE", b"".join((uint("D7", number), uint("73C5", number),
        uint("83", kind), uint("88", int(default)), uint("9C", 0),
        text("536E", name), text("22B59C", language), text("86", codec), extra)))


def opus_packets(frequency):
    lib = C.CDLL("libopus.so.0")
    lib.opus_encoder_create.argtypes = [C.c_int, C.c_int, C.c_int, C.POINTER(C.c_int)]
    lib.opus_encoder_create.restype = C.c_void_p
    lib.opus_encoder_ctl.argtypes = [C.c_void_p, C.c_int, C.POINTER(C.c_int)]
    lib.opus_encode.argtypes = [C.c_void_p, C.POINTER(C.c_int16), C.c_int,
                               C.POINTER(C.c_ubyte), C.c_int32]
    lib.opus_encoder_destroy.argtypes = [C.c_void_p]
    error = C.c_int()
    encoder = lib.opus_encoder_create(48_000, 1, 2049, C.byref(error))
    if not encoder or error.value:
        raise RuntimeError(f"Opus encoder error {error.value}")
    try:
        lookahead = C.c_int()
        if lib.opus_encoder_ctl(encoder, 4027, C.byref(lookahead)) != 0:
            raise RuntimeError("Cannot query Opus pre-skip")
        pcm = (C.c_int16 * 960)()
        buffer = (C.c_ubyte * 4000)()
        packets = []
        for packet in range(400):
            for index in range(960):
                sample = packet * 960 + index
                # Quiet in every second half-second: distinguish the tracks by pitch.
                amplitude = 6000 if sample % 48_000 < 24_000 else 0
                pcm[index] = int(amplitude * math.sin(2 * math.pi * frequency * sample / 48_000))
            count = lib.opus_encode(encoder, pcm, 960, buffer, len(buffer))
            if count <= 0:
                raise RuntimeError(f"Opus encoding failed: {count}")
            packets.append(bytes(buffer[:count]))
        return lookahead.value, packets
    finally:
        lib.opus_encoder_destroy(encoder)


def vp8_frame(number):
    image = Image.new("RGB", (320, 180), (28 + number * 4 % 128, 65, 130))
    draw = ImageDraw.Draw(image)
    draw.text((15, 25), "VIDEO ROOM alpha04", fill="white")
    draw.text((15, 55), "Synthetic SDR test fixture", fill="white")
    draw.text((15, 85), f"Position: {number / 5:.1f} s / 8.0 s", fill="white")
    draw.text((15, 115), "Audio 1: 440 Hz | Audio 2: 880 Hz", fill="white")
    draw.rectangle((15, 150, 15 + number * 7, 159), fill="white")
    output = BytesIO()
    image.save(output, "WEBP", quality=70, method=4)
    data = output.getvalue()
    assert data[:4] == b"RIFF" and data[8:16] == b"WEBPVP8 "
    length = struct.unpack_from("<I", data, 16)[0]
    frame = data[20:20 + length]
    assert frame[3:6] == bytes.fromhex("9d012a") and not (frame[0] & 1)
    return frame


def generate():
    skip, audio_low = opus_packets(440)
    other_skip, audio_high = opus_packets(880)
    assert skip == other_skip
    header = element("1A45DFA3", b"".join((uint("4286", 1), uint("42F7", 1),
        uint("42F2", 4), uint("42F3", 8), text("4282", "matroska"),
        uint("4287", 4), uint("4285", 2))))
    info = element("1549A966", uint("2AD7B1", 1_000_000) + double("4489", 8000.) +
        text("4D80", "video-room synthetic fixtures") + text("5741", "video-room alpha04"))
    private = b"OpusHead" + struct.pack("<BBHIhB", 1, 1, skip, 48_000, 0, 0)
    audio_extra = (element("63A2", private) + uint("56AA", skip * 1_000_000_000 // 48_000) +
        uint("56BB", 80_000_000) + uint("23E383", 20_000_000) +
        element("E1", double("B5", 48_000.) + uint("9F", 1)))
    tracks = element("1654AE6B", b"".join((
        track(1, 1, "Synthetic SDR video", "und", "V_VP8",
              uint("23E383", 200_000_000) + element("E0", uint("B0", 320) + uint("BA", 180)), True),
        track(2, 2, "Low tone 440 Hz", "eng", "A_OPUS", audio_extra, True),
        track(3, 2, "High tone 880 Hz", "zho", "A_OPUS", audio_extra),
        track(4, 17, "English captions", "eng", "S_TEXT/UTF8", default=True),
        track(5, 17, "中文字幕", "zho", "S_TEXT/UTF8"))))
    english = [(0, 1900, "Start: low tone / high tone"),
               (2000, 3900, "Switch audio and subtitles"),
               (4000, 5900, "Pause and seek backward"),
               (6000, 7900, "External subtitles are local only")]
    chinese = [(start, end, caption) for (start, end, _), caption in zip(english,
        ("开头：低音调 / 高音调", "切换音轨和内嵌字幕", "暂停，再向后拖动进度", "外置字幕只在本机显示"))]
    clusters = []
    for second in range(8):
        blocks = []
        for index in range(5):
            relative = index * 200
            block = size_vint(1) + struct.pack(">hB", relative, 0x80) + vp8_frame(second * 5 + index)
            blocks.append((relative, 1, element("A3", block)))
        for track_number, packets in ((2, audio_low), (3, audio_high)):
            for index in range(50):
                relative = index * 20
                block = size_vint(track_number) + struct.pack(">hB", relative, 0x80) + packets[second * 50 + index]
                blocks.append((relative, track_number, element("A3", block)))
        for track_number, captions in ((4, english), (5, chinese)):
            for start, end, caption in captions:
                if start // 1000 == second:
                    relative = start - second * 1000
                    block = size_vint(track_number) + struct.pack(">hB", relative, 0) + caption.encode("utf-8")
                    group = element("A0", element("A1", block) + uint("9B", end - start))
                    blocks.append((relative, track_number, group))
        clusters.append(element("1F43B675", uint("E7", second * 1000) +
            b"".join(data for _, _, data in sorted(blocks))))

    def cues(offset):
        points = []
        for second, cluster in enumerate(clusters):
            points.append(element("BB", uint("B3", second * 1000) +
                element("B7", uint("F7", 1) + uint("F1", offset, 8))))
            offset += len(cluster)
        return element("1C53BB6B", b"".join(points))

    cue_data = cues(0)
    actual_cues = cues(len(info) + len(tracks) + len(cue_data))
    assert len(cue_data) == len(actual_cues)
    movie = header + element("18538067", info + tracks + actual_cues + b"".join(clusters))

    def timecode(milliseconds, separator):
        return f"00:00:{milliseconds // 1000:02d}{separator}{milliseconds % 1000:03d}"

    srt = "\n\n".join(f"{index}\n{timecode(start, ',')} --> {timecode(end, ',')}\n{text}"
        for index, (start, end, text) in enumerate(chinese, 1)) + "\n"
    vtt = "WEBVTT\n\n" + "\n\n".join(
        f"{timecode(start, '.')} --> {timecode(end, '.')}\n{text}" for start, end, text in english) + "\n"
    ass = ("[Script Info]\nScriptType: v4.00+\nPlayResX: 320\nPlayResY: 180\n\n"
        "[V4+ Styles]\nFormat: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
        "Style: Default,sans-serif,22,&H00FFFFFF,&H00FFFFFF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,1,0,2,10,10,12,1\n\n"
        "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
        "\n".join(f"Dialogue: 0,0:00:{start / 1000:05.2f},0:00:{end / 1000:05.2f},Default,,0,0,0,,{text}"
            for start, end, text in chinese) + "\n")
    return {"alpha04-multitrack.mkv": movie, "zh-utf8.srt": srt.encode("utf-8"),
        "zh-gb18030.srt": srt.encode("gb18030"), "zh-utf16le.srt": b"\xff\xfe" + srt.encode("utf-16le"),
        "en.vtt": vtt.encode("utf-8"), "zh.ass": ass.encode("utf-8")}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path,
        default=Path(__file__).resolve().parents[1] / "room-core/src/test/resources/fixtures")
    args = parser.parse_args()
    files = generate()
    args.output.mkdir(parents=True, exist_ok=True)
    # Check every target before changing anything; never overwrite differing content.
    for name, data in files.items():
        target = args.output / name
        if target.exists() and target.read_bytes() != data:
            raise FileExistsError(f"Refusing to overwrite {target}; choose a fresh --output directory")
    for name, data in files.items():
        target = args.output / name
        if not target.exists():
            with target.open("xb") as stream:
                stream.write(data)
        print(json.dumps({"name": name, "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}, ensure_ascii=False))


if __name__ == "__main__":
    main()
