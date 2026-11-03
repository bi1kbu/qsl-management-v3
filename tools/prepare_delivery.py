"""Assemble the release candidate bundle from the rebuilt, verified ordinary JAR and project reference files."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def sha256(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def git(*args):
    return subprocess.check_output(['git', *args], cwd=ROOT).decode('utf-8')


def check_jar(path, version, expected):
    assert sha256(path) == expected, 'JAR differs from the specified verified artifact'
    with zipfile.ZipFile(path) as archive:
        assert archive.testzip() is None, 'invalid ordinary JAR'
        names = archive.namelist()
        descriptor = archive.read('plugin.yaml').decode('utf-8')
        manifest = archive.read('META-INF/MANIFEST.MF').decode('utf-8')
        assert re.search(r'^\s*version:\s*[\'"]?' + re.escape(version) + r'[\'"]?\s*$', descriptor, re.M)
        assert f'Implementation-Version: {version}' in manifest
        project_classes = [name for name in names if name.startswith('com/bi1kbu/qsl/')]
        assert not any('Probe' in name or 'Test' in name or 'M7TimedQsoOperations' in name
                       for name in project_classes), 'project test component in ordinary JAR'
        index = archive.read('META-INF/plugin-components.idx').decode('utf-8')
        components = [line.strip() for line in index.splitlines() if line.strip() and not line.startswith('#')]
        assert components and all(name.replace('.', '/') + '.class' in names for name in components)
        return {'sha256': expected, 'bytes': path.stat().st_size, 'componentCount': len(components),
                'ordinaryPackageHasNoProjectProbes': True}


def reference_files():
    names = sorted(set(git('ls-files', '--cached', '--others', '--exclude-standard', '-z').split('\0')) - {''})
    files = []
    for name in names:
        path = ROOT / name
        assert path.is_file() and not path.is_symlink(), f'unsupported reference file: {name}'
        assert path.resolve().is_relative_to(ROOT), f'reference leaves workspace: {name}'
        parts = PurePosixPath(name).parts
        assert not any(part in ('.git', '.dev', '.tmp', '.gradle', 'node_modules', '__pycache__', 'build')
                       for part in parts), f'private/generated path is tracked: {name}'
        assert not (path.name == '.env' or path.name.startswith('.env.') and path.name != '.env.example')
        assert path.suffix.lower() not in ('.cookies', '.pem', '.key', '.p12', '.pfx', '.pyc')
        files.append((name, path))
    return files


def verify_bundle(folder, archive_path, manifest):
    expected_names = {'MANIFEST.json', 'SHA256SUMS.txt'} | {item['path'] for item in manifest['files']}
    with zipfile.ZipFile(archive_path) as archive:
        assert len(archive.namelist()) == len(expected_names)
        assert set(archive.namelist()) == expected_names
        assert archive.testzip() is None
        for item in manifest['files']:
            data = archive.read(item['path'])
            assert len(data) == item['bytes'] and hashlib.sha256(data).hexdigest() == item['sha256']
        assert archive.read('MANIFEST.json') == (folder / 'MANIFEST.json').read_bytes()
        assert archive.read('SHA256SUMS.txt') == (folder / 'SHA256SUMS.txt').read_bytes()
    checksums = (folder / 'SHA256SUMS.txt').read_text(encoding='utf-8').splitlines()
    assert len(checksums) == len(manifest['files']) + 1
    for line in checksums:
        digest, name = line.split('  ', 1)
        assert sha256(folder / name) == digest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--expected-sha256', required=True)
    args = parser.parse_args()
    assert re.fullmatch(r'[a-f0-9]{64}', args.expected_sha256)
    version = next(line.split('=', 1)[1] for line in (ROOT / 'gradle.properties').read_text(encoding='utf-8').splitlines()
                   if line.startswith('version='))
    assert version == '3.0.0-rc.1', 'delivery requires the approved 3.0.0-rc.1 candidate version'
    jar_name = f'qsl-management-{version}.jar'
    artifact = check_jar(ROOT / 'build/libs' / jar_name, version, args.expected_sha256)
    references = reference_files()
    base = ROOT / 'build/delivery'
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    folder = base / f'qsl-management-{version}-candidate-{stamp}'
    archive_path = base / (folder.name + '.zip')
    assert folder.resolve().is_relative_to(base.resolve()) and archive_path.resolve().is_relative_to(base.resolve())
    assert not folder.exists() and not archive_path.exists(), 'candidate output exists; inspect it instead of overwriting'
    folder.mkdir(parents=True)
    (folder / 'plugin').mkdir()
    shutil.copyfile(ROOT / 'build/libs' / jar_name, folder / 'plugin' / jar_name)
    for name, path in references:
        target = folder / 'reference' / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, target)
    (folder / 'START-HERE.md').write_text(
        '# QSL Management 首期候选交付资料\n\n'
        f'普通包版本：`{version}`。这是首期发布候选交付，仍待首期剩余验收，不是正式发布声明。\n\n'
        f'安装文件：[普通插件JAR](plugin/{jar_name})。其SHA-256为`{args.expected_sha256}`，'
        '该候选版本已重新构建并经本轮核验；本脚本仅复制指定哈希的已验证产物，不执行构建。\n\n'
        '阅读顺序：\n\n'
        '1. [版本说明与待验范围](reference/docs/delivery/m7-05-release-notes.md)\n'
        '2. [安装、升级与备份恢复](reference/docs/operations/installation-and-maintenance.md)\n'
        '3. [日常使用手册](reference/docs/operations/user-guide.md)\n'
        '4. [字段与文件兼容](reference/docs/operations/fields-and-compatibility.md)\n'
        '5. [交付核验记录](reference/docs/delivery/m7-05-verification.md)\n\n'
        '`MANIFEST.json`列出实际文件和逐文件哈希；`SHA256SUMS.txt`还包含清单自身的哈希。'
        '`reference`保留本次工程与文档快照，便于追溯源码引用和历史验证；它不是另一份运行插件，'
        '其中测试工具不属于安装步骤。私有环境、账号凭据、业务备份及内部测试JAR不包含在内。\n\n'
        '后台窄屏、N1MM外部实测及M7-01/M7-02剩余范围仍待验。'
        '历史报告分别对应其记载版本；不把参考工程可重新构建等同已证明逐字节可复现。\n',
        encoding='utf-8', newline='\n')
    entries = [{'path': path.relative_to(folder).as_posix(), 'bytes': path.stat().st_size, 'sha256': sha256(path)}
               for path in sorted(folder.rglob('*')) if path.is_file()]
    manifest = {'version': version, 'status': 'RELEASE_CANDIDATE',
                'createdAt': datetime.now(timezone.utc).isoformat(), 'sourceCommit': git('rev-parse', 'HEAD').strip(),
                'workingTreeChanges': git('status', '--short').splitlines(), 'artifact': artifact,
                'productRebuilt': True, 'files': entries}
    manifest_path = folder / 'MANIFEST.json'
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n')
    sums = [f"{item['sha256']}  {item['path']}" for item in entries]
    sums.append(f'{sha256(manifest_path)}  MANIFEST.json')
    (folder / 'SHA256SUMS.txt').write_text('\n'.join(sums) + '\n', encoding='utf-8', newline='\n')
    with zipfile.ZipFile(archive_path, 'x', compression=zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
        for path in sorted(folder.rglob('*')):
            if path.is_file():
                archive.write(path, path.relative_to(folder).as_posix())
    verify_bundle(folder, archive_path, manifest)
    summary = {'version': version, 'status': manifest['status'], 'artifact': artifact,
               'archive': archive_path.relative_to(ROOT).as_posix(), 'archiveSha256': sha256(archive_path),
               'archiveBytes': archive_path.stat().st_size, 'payloadFiles': len(entries), 'archiveVerified': True}
    archive_path.with_suffix('.zip.sha256').write_text(
        f"{summary['archiveSha256']}  {archive_path.name}\n", encoding='utf-8', newline='\n')
    (base / 'm7-05-candidate-verification.json').write_text(
        json.dumps(summary, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n')
    print(json.dumps(summary, ensure_ascii=False))


if __name__ == '__main__':
    main()
