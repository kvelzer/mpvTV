Rubik static font reproduction

The variable input is the exact Google Fonts revision recorded in upstream.json,
with its authentic OFL. Generate static weights using the pinned portable tool:

    python3 -m venv <font-environment>
    <font-environment>/bin/pip install --require-hashes -r tools/fonts/requirements.txt
    <font-environment>/bin/python scripts/fonts/derive-rubik.py --output <temporary-output>

Compare the outputs with app/src/main/assets/fonts and the packaged
licenses/rubik/derivation.json. Native-wheel and portable-wheel derivations were
independently compared byte-for-byte. The application build consumes the retained
static fonts; it needs no network access or font tool invocation.
