import hashlib
import io
import sys
import zipfile


def digests(archive, prefix=""):
    found = {}
    for name in archive.namelist():
        if name.endswith("/"):
            continue
        data = archive.read(name)
        if name.endswith(".jar"):
            found.update(digests(zipfile.ZipFile(io.BytesIO(data)), prefix + name + "!"))
        else:
            found[prefix + name] = hashlib.sha256(data).hexdigest()
    return found


first, second = (digests(zipfile.ZipFile(path)) for path in sys.argv[1:3])
different = sorted(name for name in first.keys() | second.keys() if first.get(name) != second.get(name))
print("\n".join(different) if different else f"{len(first)} files match")
sys.exit(1 if different else 0)
