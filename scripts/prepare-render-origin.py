#!/usr/bin/env python3
"""Offline, bench-only relocation of a reviewed Git tree. No remote or runtime class loading."""
from pathlib import Path
import subprocess

REVISION = 'b822cddb135c3d852f609717898ec2f8fa22acf0'
PACKAGE = 'io.github.jnesew.comicviewer'
ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / 'app/build/generated/benchOrigin/java'
JAVA = Path('java') / PACKAGE.replace('.', '/')
MAIN = Path('app/src/main') / JAVA


def git(*args):
    return subprocess.check_output(['git', '--no-replace-objects', *args], cwd=ROOT, text=True)


def relocate(source):
    return source.replace(PACKAGE + '.render', PACKAGE + '.originrender')


def main():
    files = git('ls-tree', '--name-only', f'{REVISION}:{MAIN}/render').splitlines()
    sources = {}
    for name in files:
        if not name.endswith('.java') or name == 'PagePreviewLoader.java':
            continue
        source = git('show', f'{REVISION}:{MAIN}/render/{name}')
        sources[name] = relocate(source).replace('import ' + PACKAGE + '.util.RenderedTilePolicy;', '')
    sources['RenderedTilePolicy.java'] = git('show', f'{REVISION}:{MAIN}/util/RenderedTilePolicy.java').replace(
        'package ' + PACKAGE + '.util;', 'package ' + PACKAGE + '.originrender;')
    sources['BenchTiles.java'] = relocate((ROOT / 'app/src/renderBench' / JAVA / 'render/BenchTiles.java').read_text())

    # Compile the same workload against each static API. Never rewrite measured actions.
    runner = (ROOT / 'app/src/renderBench' / JAVA / 'bench/BenchRunner.java').read_text()
    runner = runner.replace(PACKAGE + '.render.*', PACKAGE + '.originrender.*')
    runner = runner.replace('BenchRunner', 'OriginRunner').replace('BenchBinding', 'OriginBinding')
    stamp = PACKAGE + '.BuildConfig.BENCH_SOURCE'
    if runner.count(stamp) != 1:
        raise ValueError('Missing unique renderer stamp')
    sources['OriginRunner.java'] = runner.replace(stamp, '"' + REVISION + '"')
    for name, source in sources.items():
        package = 'bench' if name == 'OriginRunner.java' else 'originrender'
        target = OUT / PACKAGE.replace('.', '/') / package / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(source)
    print(f'Included offline render baseline {REVISION}')


if __name__ == '__main__':
    main()
