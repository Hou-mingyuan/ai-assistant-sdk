"""Check a built Starter against a local, authored retrieval fixture. Python 3.11+, JDK 21."""
import argparse
import hashlib
import json
import os
import re
import subprocess
import tempfile
from pathlib import Path
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def run(reactor):
    version = (reactor / 'VERSION').read_text(encoding='utf-8').strip()
    if not re.fullmatch(r'\d+\.\d+\.\d+(?:-[\w.-]+)?', version):
        raise ValueError('Invalid SDK version')
    starter = reactor / f'ai-assistant-server/target/ai-assistant-spring-boot-starter-{version}.jar'
    jars = [reactor / f'ai-assistant-{name}/target/ai-assistant-{name}-{version}.jar'
            for name in ('demo', 'service')]
    inputs = [starter, *jars, HERE / 'cases.tsv', HERE / 'sources.tsv', HERE / 'TravelCases.java']
    manifest = {path.name: digest(path) for path in inputs}
    with tempfile.TemporaryDirectory(prefix='trip-fixture-') as tmp:
        scratch = Path(tmp)
        libs = scratch / 'lib'
        libs.mkdir()
        for jar in jars:
            with ZipFile(jar) as archive:
                nested = 'BOOT-INF/lib/' + starter.name
                if archive.namelist().count(nested) != 1 or (
                    hashlib.sha256(archive.read(nested)).hexdigest() != manifest[starter.name]
                ):
                    raise ValueError(f'Starter differs from the one inside {jar.name}')
                if jar == jars[-1]:
                    for entry in archive.infolist():
                        if not re.fullmatch(r'BOOT-INF/lib/[a-zA-Z0-9_.+-]+\.jar', entry.filename):
                            continue
                        with (libs / Path(entry.filename).name).open('xb') as out:
                            out.write(archive.read(entry))
        env = {key: value for key, value in os.environ.items()
               if key.upper() in {'SYSTEMROOT', 'WINDIR', 'COMSPEC', 'PATH', 'PATHEXT',
                                  'JAVA_HOME', 'LANG', 'LC_ALL'}}
        env.update(HOME=tmp, USERPROFILE=tmp, TEMP=tmp, TMP=tmp, TMPDIR=tmp)
        cp = os.pathsep.join([tmp, str(libs / '*')])
        subprocess.run(['javac', '--release', '21', '-proc:none', '-encoding', 'UTF-8',
                        '-sourcepath', tmp, '-cp', cp, '-d', tmp, HERE / 'TravelCases.java'],
                       env=env, cwd=scratch, timeout=90, check=True)
        proc = subprocess.run(['java', '-Dfile.encoding=UTF-8', f'-Djava.io.tmpdir={tmp}',
                               '-cp', cp, 'TravelCases', HERE, scratch], env=env, cwd=scratch,
                              stdout=subprocess.PIPE, timeout=180, check=True)
        rows = [line.removeprefix('TRAVEL_RESULT ') for line in proc.stdout.decode('utf-8').splitlines()
                if line.startswith('TRAVEL_RESULT ')]
        if len(rows) != 1:
            raise RuntimeError('Missing travel evidence')
        scores = json.loads(rows[0])
    if manifest != {path.name: digest(path) for path in inputs}:
        raise RuntimeError('Inputs changed during the run')
    entries = [line for line in (HERE / 'cases.tsv').read_text(encoding='utf-8').splitlines()
               if line and not line.startswith('#')]
    if set(scores) != {'lexical', 'hybrid'}:
        raise RuntimeError('Missing retrieval mode')
    for group in scores.values():
        if group['scopeChecks'] != 2 * len(entries) or group['answerable'] + group['absent'] != 2 * len(entries):
            raise RuntimeError('Incomplete fixture coverage')
    return {'fixture': 'synthetic-retrieval-only', 'version': version, 'questions': len(entries),
            'limits': [1, 6], 'sha256': manifest, 'results': scores}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('reactor', type=Path, help='Built Maven reactor or extracted reactor directory')
    report = run(parser.parse_args().reactor.resolve(strict=True))
    print(json.dumps(report, ensure_ascii=False, indent=2))
    raise SystemExit(int(any(values[key] for values in report['results'].values()
                             for key in ('wrongSource', 'falseRefusal', 'falseHit', 'outOfScope'))))
