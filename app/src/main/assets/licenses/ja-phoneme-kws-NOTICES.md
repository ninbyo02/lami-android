# Sources and dependency licenses

Included weights/configuration and newly authored runtime code are Apache-2.0.
The runtime's normalization and phone conventions derive from the Apache-2.0
[Icefall recipe](https://github.com/mitsu-h/icefall/tree/0cb37f51f3ec5b937920663694bed6ee3330932b/egs/commonvoice/KWS).
The neural architecture/training loop and ONNX exporter are maintained in
[Icefall WenetSpeech KWS](https://github.com/mitsu-h/icefall/tree/0cb37f51f3ec5b937920663694bed6ee3330932b/egs/wenetspeech/KWS).
Preserve the existing copyright and license notices when copying recipe code.

Dependencies are installed separately; no dependency wheel, binary, or
dictionary is redistributed in this model package. Their own licenses apply:

- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx): Apache-2.0.
- [pyopenjtalk-plus](https://github.com/tsukumijima/pyopenjtalk-plus): MIT wrapper;
  its [license section](https://github.com/tsukumijima/pyopenjtalk-plus#license)
  identifies OpenJTalk, dictionary, and other component terms separately.
- [NumPy](https://github.com/numpy/numpy): BSD-3-Clause.
- [SoundFile](https://github.com/bastibe/python-soundfile): BSD-3-Clause;
  its native audio library has separate terms.

Common Voice is training data, not a bundled dependency. Obtain the exact
dataset through Mozilla and review its data license, datasheet, and
[Data Collective platform terms](https://mozilladatacollective.com/terms/consumers).
The data license does not relicense this software or the trained weights.
Audio, source transcripts/TSVs, manifests, individual predictions, and logs
are intentionally absent. Aggregate metrics and source-file hashes are included.
