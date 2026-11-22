"""Send classroom audio in bounded mono WAV chunks to DashScope."""
import base64
import io
from pathlib import Path
import subprocess
import wave

from imageio_ffmpeg import get_ffmpeg_exe
from openai import OpenAI

from ali_client import load_aliyun_config

ASR_MODEL = "qwen3-asr-flash"


def transcribe(path: Path) -> str:
    config = load_aliyun_config()
    command = [get_ffmpeg_exe(), "-nostdin", "-v", "error", "-i", str(path), "-vn",
               "-ac", "1", "-ar", "16000", "-f", "s16le", "pipe:1"]
    parts = []
    with OpenAI(api_key=config.api_key, base_url=config.base_url, timeout=config.timeout_seconds) as client:
        with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as decoder:
            try:
                while pcm := decoder.stdout.read(90 * 16000 * 2):
                    buf = io.BytesIO()
                    with wave.open(buf, "wb") as wav:
                        wav.setparams((1, 2, 16000, 0, "NONE", "not compressed"))
                        wav.writeframes(pcm)
                    data = base64.b64encode(buf.getvalue()).decode("ascii")
                    response = client.chat.completions.create(
                        model=ASR_MODEL,
                        messages=[{"role": "user", "content": [
                            {"type": "input_audio", "input_audio": {"data": "data:audio/wav;base64," + data}}
                        ]}],
                        extra_body={"asr_options": {"language": "zh"}},
                    )
                    parts.append((response.choices[0].message.content or "").strip())
                if decoder.wait() or not parts:
                    raise ValueError("录音解码失败或录音为空")
            finally:
                decoder.stdout.close()
                if decoder.poll() is None:
                    decoder.kill()
    return "\n".join(filter(None, parts)) or "无清晰语音。"
