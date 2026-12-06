# Cross-check out.json against the official TAP-02 reference evaluator (all 256 inputs).
import json, sys, pathlib
sys.path.insert(0, sys.argv[1])  # dir holding TAP-02 reference.py
import reference as R
o = json.loads((pathlib.Path(__file__).parent / "out.json").read_text())
c = R.load(bytes.fromhex(o["netlist"][2:]), o["nIn"], o["nOut"])
bad = 0
for x, want in o["vectors"]:
    _, outs = R.beat(c, [], R.unpack(bytes([x]), o["nIn"]))
    got = R.pack(outs)[0]
    bad += got != want
print(f"TAP-02 reference: {256-bad}/256 match, gates={c.n_gates}, state={c.n_state}")
sys.exit(1 if bad else 0)
