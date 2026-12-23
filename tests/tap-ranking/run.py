#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Run the shared Japanese tap cases on the JVM, or both hosts with --viewer."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unicodedata

here = Path(__file__).resolve().parent
root = here.parents[1]
swift = root / 'swift-dictionary'
java = root / 'android/java/moe/sui/dictionary'
cases = json.loads((here / 'golden.json').read_text())
parser = argparse.ArgumentParser(description=__doc__)
mode = parser.add_mutually_exclusive_group(required=True)
mode.add_argument('--jvm-only', action='store_true', help='Run only the Android resolver')
mode.add_argument('--viewer', type=Path, help='checkout of an app with a built macOS Debug target')
args = parser.parse_args()

def line(case):
    cols = [case['scan'], case.get('hint', ''), case.get('left', ''), str(case.get('limit', 16))]
    for query, results in [(case['scan'], case['hits']), *case.get('lookups', {}).items()]:
        for row in results:
            assert 2 <= len(row) <= 5
            cols.extend([query, *row, *([''] * (5-len(row)))])
    return '\t'.join(cols) + '\n'

source = ''.join(map(line, cases))
def execute(label, command):
    proc = subprocess.run(command, input=source, text=True, encoding='utf-8',
                          cwd=temp, stdout=subprocess.PIPE, check=True)
    errors = 0
    for case, output in zip(cases, proc.stdout.splitlines(), strict=True):
        if case['expected'] != output.split('\t'):
            errors += 1
            print(label, case['scan'], case.get('hint'), 'expected', case['expected'],
                  'got', output.split('\t'))
    print(f'{label}: {len(cases)-errors}/{len(cases)} passed')
    return errors

with tempfile.TemporaryDirectory() as path:
    temp = Path(path)
    # Use an independent byte oracle. Swift String equality alone hides NFD/NFC differences.
    probes = ['ｶﾞﾗｽ', 'ﾀｲﾌﾟ', 'なんたﾞ', 'かﾞ', 'ﾃﾞｽ', 'ｳﾞ', 'ｶﾒﾗ']
    for start, end in ((0x3041, 0x3096), (0x30a1, 0x30fa), (0xff66, 0xff9d)):
        for cp in range(start, end + 1):
            for mark in 'ﾞﾟ':
                pair = chr(cp) + mark
                if len(unicodedata.normalize('NFKC', pair)) == 1:
                    probes.append(pair)
    (temp / 'kana.tsv').write_text(''.join(
        f"①{raw}２\t①{unicodedata.normalize('NFKC', raw)}２\n" for raw in probes), encoding='utf-8')
    model = swift / 'JapaneseBoundary.bin'
    if hashlib.sha256(model.read_bytes()).hexdigest() != '814cb6135cce85b25899fb3d269759fd8729b423597e95f84b10007c09ed785c':
        raise ValueError("Unexpected JapaneseBoundary.bin. Check both platform loaders before changing weights.")
    shutil.copy2(model, temp)
    subprocess.run(['javac', '--release', '17', '-encoding', 'UTF-8', '-d', temp,
                    *sorted(java.glob('Japanese*.java')), here / 'Golden.java'], check=True)
    count = execute('JVM', ['java', '-Dfile.encoding=UTF-8', '-cp', temp, 'moe.sui.dictionary.Golden'])
    if args.jvm_only:
        print("Swift: skipped by explicit --jvm-only")
    if args.viewer:
        build = args.viewer.resolve() / 'build'
        objects = build / 'DD/Build/Products/Debug'
        subprocess.run(['xcrun', 'swiftc', '-module-cache-path', temp / 'cache',
                        '-swift-version', '5', '-parse-as-library', '-cxx-interoperability-mode=default',
                        '-Xcc', '-std=c++2b', '-I', build / 'SourcePackages/checkouts/hoshidicts/include',
                        swift / 'LookupEngine.swift', swift / 'CxxStringInterop.swift',
                        *sorted(swift.glob('Japanese*.swift')), here / 'Golden.swift',
                        objects / 'CHoshiDicts.o', objects / 'libzstd.o', '-o', temp / 'golden'], check=True)
        count += execute('Swift', [temp / 'golden'])
    raise SystemExit(int(count > 0))
