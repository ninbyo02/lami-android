#!/usr/bin/env python3
"""Build only this Talker shim using the existing pinned host ET libraries."""
import json
from pathlib import Path
import subprocess

root = Path(__file__).resolve().parent
original = json.loads(Path("/mnt/cache/lami-tts-stream-20261116/native/host/capi-build-commands.json").read_text())
out = root / "host"
out.mkdir(exist_ok=True)
compile_args = [x for x in original["compile"] if not x.startswith("-DLAMI_QWEN")]
for flag, value in [("-o", out / "talker.o"), ("-MF", out / "talker.o.d"),
                    ("-MT", out / "talker.o"), ("-c", root / "talker_capi.cpp")]:
    compile_args[compile_args.index(flag) + 1] = str(value)
link_args = original["link"][:]
link_args[link_args.index("-o") + 1] = str(out / "liblami_talker_host.so")
old_object = next(x for x in link_args if x.endswith("/capi.cpp.o"))
link_args[link_args.index(old_object)] = str(out / "talker.o")
link_args = [x for x in link_args if "ggml" not in x and x not in ("-Wl,--start-group", "-Wl,--end-group")]
link_args = [("-Wl,-soname,liblami_talker_host.so" if x.startswith("-Wl,-soname,") else
              "-Wl,--version-script=" + str(root / "talker.exports") if x.startswith("-Wl,--version-script=") else x)
             for x in link_args]
(out / "build-commands.json").write_text(json.dumps(dict(cwd=original["cwd"], compile=compile_args, link=link_args), indent=2)+"\n")
with (out / "build.log").open("w") as log:
    subprocess.run(compile_args, cwd=original["cwd"], stdout=log, stderr=subprocess.STDOUT, check=True)
    subprocess.run(link_args, cwd=original["cwd"], stdout=log, stderr=subprocess.STDOUT, check=True)
print(out / "liblami_talker_host.so")
