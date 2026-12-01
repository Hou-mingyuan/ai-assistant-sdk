"""Verify the two security-sensitive libraries in a repackaged Spring Boot JAR."""

import hashlib
import sys
from pathlib import Path
from zipfile import ZipFile

VERSION = "6.2.19-ltslab.1"
# SHA-256 of the exact jars in the signed ltslab release archive.
EXPECTED = {
    "spring-webmvc": "4b1a5d0aebc23aae6afd4b1bc6c056ea27a61bdad5548cb5cf8caafcbc38f454",
    "spring-webflux": "b793263864cb9c2b43d97186a40de12a5e1aa23243b90123c957d0e7748c2a6e",
}

for path in sys.argv[1:]:
    with ZipFile(path) as artifact:
        for module, digest in EXPECTED.items():
            expected = f"BOOT-INF/lib/{module}-{VERSION}.jar"
            matches = [n for n in artifact.namelist() if n.startswith(f"BOOT-INF/lib/{module}-")]
            if matches != [expected] or hashlib.sha256(artifact.read(expected)).hexdigest() != digest:
                sys.exit(f"{path}: expected exactly one verified {module} jar, found {matches}")
            print(f"{Path(path).name}: verified {module} {VERSION}")
