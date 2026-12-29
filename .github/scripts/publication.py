"""检查本地 Maven 发布物，按模块补发并核对正式库中的文件。"""

import hashlib
import json
import os
import shutil
import sys
import time
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import urlopen

GROUP = "top.wcpe.taboolib.ioc"
REPOSITORY = "https://maven.wcpe.top/repository/maven-releases"
FACADE = "taboolib-ioc"
ANNOTATION, API, CORE, TEST = (f"{FACADE}-{suffix}" for suffix in ("annotation", "api", "core", "test"))
DEPENDENCIES = {
    ANNOTATION: set(),
    API: {ANNOTATION},
    CORE: {API},
    FACADE: {API, CORE},
    TEST: {FACADE, ANNOTATION},
}
ASSETS = (ANNOTATION, API, CORE)
SUFFIXES = (".pom", ".module", ".jar", "-sources.jar")


def check_module(directory, module, version):
    stem = f"{module}-{version}"
    pom = ET.parse(directory / f"{stem}.pom")
    coordinates = tuple(pom.findtext(f"{{*}}{key}") for key in ("groupId", "artifactId", "version"))
    if coordinates != (GROUP, module, version):
        raise ValueError(f"{module} 的 POM 坐标不正确")
    dependencies = {
        (item.findtext("{*}artifactId"), item.findtext("{*}version"))
        for item in pom.findall("{*}dependencies/{*}dependency")
        if item.findtext("{*}groupId") == GROUP
    }
    expected = {(name, version) for name in DEPENDENCIES[module]}
    if dependencies != expected:
        raise ValueError(f"{module} 的 POM 内部依赖或版本不正确")

    metadata = json.loads((directory / f"{stem}.module").read_bytes())
    if tuple(metadata["component"][key] for key in ("group", "module", "version")) != coordinates:
        raise ValueError(f"{module} 的 Gradle 坐标与 POM 不符")
    variants = metadata["variants"]
    refs = {
        (dep["module"], dep["version"]["requires"])
        for variant in variants for dep in variant.get("dependencies", []) if dep["group"] == GROUP
    }
    if refs != expected:
        raise ValueError(f"{module} 的 Gradle 内部依赖或版本不正确")

    for suffix, extensions in [(".jar", (".class",)), ("-sources.jar", (".kt", ".java"))]:
        jar = directory / (stem + suffix)
        entries = [f for v in variants for f in v.get("files", []) if f["name"] == jar.name]
        digest = hashlib.sha256(jar.read_bytes()).hexdigest()
        if not entries or any(f["sha256"] != digest or f["size"] != jar.stat().st_size for f in entries):
            raise ValueError(f"{jar.name} 与 Gradle 元数据不符")
        with zipfile.ZipFile(jar) as archive:
            # 聚合门面通过 POM 引入 API 和核心模块，本身不含实现。
            has_content = any(name.endswith(extensions) for name in archive.namelist())
            if archive.testzip() or (module != FACADE and not has_content):
                raise ValueError(f"{jar.name} 损坏或缺少有效内容")


def download(path):
    # 只匿名读正式库。网络故障或认证错误不能当成目标版本不存在。
    for attempt in range(3):
        try:
            with urlopen(f"{REPOSITORY}/{path.as_posix()}", timeout=20) as response:
                return response.read()
        except HTTPError as error:
            if error.code == 404:
                return None
            if error.code < 500 or attempt == 2:
                raise
        except (URLError, TimeoutError):
            if attempt == 2:
                raise
        time.sleep(2 ** attempt)


def needs_upload(files, fetch=download):
    missing = 0
    for path, content in files.items():
        data = fetch(path)
        if data is None:
            missing += 1
        elif data != content:
            raise ValueError(f"{path.name} 已存在但内容不同，禁止覆盖正式版")
    if 0 < missing < len(files):
        raise ValueError(f"{next(iter(files)).parent} 已有部分文件，需核对仓库后再处理")
    return missing == len(files)


def main(mode, version, temp):
    if mode not in ("check", "plan", "verify"):
        raise ValueError("未知发布操作")
    stage = temp / "ioc-stage"
    assets = temp / "ioc-assets"
    tasks = []
    for module in DEPENDENCIES:
        relative = Path(GROUP.replace(".", "/"), module, version)
        stem = f"{module}-{version}"
        if mode == "check":
            check_module(stage / relative, module, version)
            if module in ASSETS:
                assets.mkdir(exist_ok=True)
                shutil.copyfile(stage / relative / f"{stem}.jar", assets / f"{stem}.jar")
        else:
            files = {relative / (stem + suffix): (stage / relative / (stem + suffix)).read_bytes()
                     for suffix in SUFFIXES}
            if needs_upload(files):
                if mode == "verify":
                    raise ValueError(f"正式库缺少 {stem}")
                tasks.append(f":{module}:publishMavenPublicationToMavenRepository")
        print(f"{stem} 检查完成")
    if mode == "plan":
        (temp / "ioc-tasks").write_text("".join(task + "\n" for task in tasks), encoding="utf-8")


if __name__ == "__main__":
    main(sys.argv[1], os.environ["VERSION"], Path(os.environ["RUNNER_TEMP"]))
