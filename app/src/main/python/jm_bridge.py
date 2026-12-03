# -*- coding: utf-8 -*-
"""
JMComic PDF Downloader - Python Bridge
"""

import os
import re
import shutil
import sys
import traceback
import io
import json


# ---- Mock curl_cffi & async modules BEFORE any jmcomic import ----
# curl_cffi has native .pyd/.so incompatible with Android.
# jmcomic 2.7.2 added async modules that import curl_cffi at module level.
# We mock them here so the entire import chain succeeds cleanly.
import types as _types
import importlib.abc as _abc
import importlib.machinery as _mach

# 1) Pre-seed sys.modules with fake curl_cffi packages
_curl_cffi = _types.ModuleType("curl_cffi")
_curl_cffi.__path__ = []
_curl_cffi_requests = _types.ModuleType("curl_cffi.requests")
class _DummyAsyncSession: pass
_curl_cffi_requests.AsyncSession = _DummyAsyncSession


class _RequestsCompatSession:
    """curl_cffi.requests.Session 的降级替身：去掉 impersonate 等
    curl_cffi 专有参数后委托给真实 requests.Session。

    背景：jmcomic 2.7.12 的 JmModuleConfig.get_html_url() 域名探测
    默认走 curl_cffi_session（带 impersonate 参数），Android 上
    curl_cffi 被 mock，此前探测直接失败退回内置域名。此替身让
    探测真正可用（走 requests），提升域名轮换时的容错。
    """

    def __init__(self, **kwargs):
        import requests as _requests
        kwargs.pop('impersonate', None)
        kwargs.pop('default_headers', None)
        headers = kwargs.pop('headers', None)
        self._s = _requests.Session()
        if headers:
            self._s.headers.update(headers)
        for k, v in kwargs.items():
            if v is not None:
                setattr(self._s, k, v)

    def get(self, *a, **kw):
        return self._s.get(*a, **kw)

    def post(self, *a, **kw):
        return self._s.post(*a, **kw)


_curl_cffi_requests.Session = _RequestsCompatSession
_curl_cffi.requests = _curl_cffi_requests
sys.modules["curl_cffi"] = _curl_cffi
sys.modules["curl_cffi.requests"] = _curl_cffi_requests

# 2) MetaPathFinder: mock jmcomic's async sub-modules so __init__.py's
#    `from .jm_async_client import AsyncJmApiClient` etc. don't crash.
_MOCKED_JM_MODULES = {
    "jmcomic.jm_async_client",
    "jmcomic.jm_async_downloader",
}

class _JmAsyncModuleLoader(_abc.Loader):
    """Loader that creates an empty mock module."""
    def create_module(self, spec):
        mod = _types.ModuleType(spec.name)
        # Provide the class that __init__.py expects
        if spec.name == "jmcomic.jm_async_client":
            # 2.7.12 的 __init__.py 需要这三个名字
            class _MockAbstractAsyncJmClient: pass
            class _MockAsyncJmHtmlClient: pass
            class _MockAsyncJmApiClient: pass
            mod.AbstractAsyncJmClient = _MockAbstractAsyncJmClient
            mod.AsyncJmHtmlClient = _MockAsyncJmHtmlClient
            mod.AsyncJmApiClient = _MockAsyncJmApiClient
        if spec.name == "jmcomic.jm_async_downloader":
            class _MockJmAsyncDownloader: pass
            mod.JmAsyncDownloader = _MockJmAsyncDownloader
        return mod

    def exec_module(self, module):
        pass

class _JmAsyncFinder(_abc.MetaPathFinder):
    def find_spec(self, fullname, path=None, target=None):
        if fullname in _MOCKED_JM_MODULES:
            spec = _mach.ModuleSpec(fullname, _JmAsyncModuleLoader(), is_package=False)
            return spec
        return None

sys.meta_path.insert(0, _JmAsyncFinder())
# --------------------------------------------------------------


def _open_image_via_android(fp) -> "PIL.Image":
    """
    Decode an image using Android's native BitmapFactory (supports WebP),
    re-encode as JPEG, and return a PIL Image.
    Accepts bytes (HTTP response body), str (filepath), or file-like object.
    """
    from android.graphics import BitmapFactory, Bitmap
    from java.io import ByteArrayOutputStream
    from PIL import Image

    # Normalize input to bytes
    if isinstance(fp, bytes):
        data = fp
    elif isinstance(fp, str):
        with open(fp, 'rb') as fh:
            data = fh.read()
    else:
        # BytesIO or similar
        pos = fp.tell()
        fp.seek(0)
        data = fp.read()
        fp.seek(pos)

    bitmap = BitmapFactory.decodeByteArray(data, 0, len(data))
    if bitmap is None:
        raise RuntimeError("Android BitmapFactory could not decode image")

    stream = ByteArrayOutputStream()
    try:
        bitmap.compress(Bitmap.CompressFormat.JPEG, 95, stream)
    finally:
        bitmap.recycle()

    jpeg_bytes = stream.toByteArray()
    stream.close()
    return Image.open(io.BytesIO(jpeg_bytes))


def _write_progress(output_dir, stage, current=0, total=0, message=""):
    """Write a progress.json file for the Kotlin side to poll."""
    try:
        path = os.path.join(output_dir, "progress.json")
        with open(path, 'w') as f:
            json.dump({
                "stage": stage,
                "current": current,
                "total": total,
                "message": message,
            }, f)
    except Exception:
        pass


def _debug_log(output_dir, msg):
    """Append a debug line to debug.log (readable via adb run-as)."""
    try:
        path = os.path.join(output_dir, "debug.log")
        with open(path, 'a') as f:
            f.write(msg + '\n')
    except Exception:
        pass


def _write_comic_info(comic_dir, album_id, title):
    """Write comic_info.json for the settings screen to discover."""
    try:
        with open(os.path.join(comic_dir, "comic_info.json"), 'w') as f:
            json.dump({"album_id": str(album_id), "title": title}, f, ensure_ascii=False)
    except Exception:
        pass


def _detect_emulator_proxy():
    """
    Auto-detect a local HTTP proxy on common ports.
    Tries 10.0.2.2 (Android emulator host) and 127.0.0.1 (real device).
    Returns proxy URL or empty string.
    """
    import socket
    for host in ('10.0.2.2', '127.0.0.1'):
        for port in (7897, 7890, 10809, 10808):
            try:
                s = socket.socket()
                s.settimeout(0.3)
                s.connect((host, port))
                s.close()
                return 'http://{}:{}'.format(host, port)
            except Exception:
                pass
    return ''


def _translate_error(exc: Exception) -> str:
    """将 Python 异常翻译为简短中文消息（10字以内）。"""
    exc_type = type(exc).__name__
    exc_msg = str(exc) if str(exc) else ""

    # 网络 / 连接类
    if exc_type in ('ConnectionError', 'MaxRetryError', 'NewConnectionError',
                    'ProtocolError', 'RemoteDisconnected', 'RequestRetryAllFailException'):
        return '网络连接失败'

    if 'Timeout' in exc_type or 'timeout' in exc_msg.lower():
        return '连接超时'

    if 'ProxyError' in exc_type:
        return '代理连接失败'

    if 'SSLError' in exc_type:
        return '证书验证失败'

    # JM 业务类
    if 'MissingAlbumPhotoException' in exc_type or 'MissingAlbumPhoto' in exc_type:
        return '漫画不存在'

    if 'JsonDataException' in exc_type or 'JmException' in exc_type:
        return '服务器异常'

    if 'AssertionError' in exc_type:
        return '请求被拒'

    # 文件 / 本地类
    if exc_type == 'FileNotFoundError':
        return '文件未找到'

    if 'Permission' in exc_type:
        return '权限不足'

    # 导入 / 模块类
    if exc_type in ('ImportError', 'ModuleNotFoundError'):
        return '模块加载失败'

    # 数据解析类
    if 'JSONDecodeError' in exc_type or 'YAMLError' in exc_type:
        return '数据解析失败'

    # RuntimeError
    if exc_type == 'RuntimeError':
        if 'no valid images' in exc_msg:
            return '无有效图片'
        if 'BitmapFactory' in exc_msg:
            return '图片解码失败'

    # 兜底
    return '下载失败'


# 官方域名自动探测开关。开启后，当用户未填「备用域名」时，会依次尝试 JM 官方
# 永久跳转链接与官方发布页来自动获取最新可用域名，让你无需手动知道任何域名。
# 这两个官方源与库内置的字节云(newsvr)自动更新是*不同*的域名，在部分地区
# 可能绕开封锁，从而让「无需手动填域名也能用」成为可能。
OFFICIAL_DOMAIN_DISCOVERY = True


def _host_of(url: str):
    """从 URL 中提取 host（去掉端口），失败返回空串。"""
    try:
        from urllib.parse import urlparse
        netloc = urlparse(url).netloc
        return netloc.split(':')[0]
    except Exception:
        return ''


def _discover_jm_domains(proxy: str):
    """
    自动探测可用的 JM 域名（零用户知识）。

    探测顺序:
      1) JM 官方永久跳转链接  jm365.work/3YeBdF -> 当前可用域名
      2) JM 官方发布页        jmcomicgo.org       -> 列出全部域名

    返回去重后的域名列表；两个官方源都不可达时返回 []（调用方会退回
    库内置默认域名 + 字节云自动更新，保留原有行为）。
    """
    if not OFFICIAL_DOMAIN_DISCOVERY:
        return []

    try:
        from jmcomic.jm_config import JmModuleConfig
    except Exception as e:
        print("JM_DISCOVER: cannot import JmModuleConfig:", e, file=sys.stderr)
        return []

    import socket
    found = []
    old_to = socket.getdefaulttimeout()
    socket.setdefaulttimeout(10)  # 限时，避免网络不可达时卡死
    try:
        # 1) 官方永久跳转链接：jm365.work/3YeBdF -> 当前可用域名
        try:
            url = JmModuleConfig.get_html_url()
            host = _host_of(url)
            if host and 'jm365' not in host.lower():
                found.append(host)
                print("JM_DISCOVER: via permanent-link ->", host, file=sys.stderr)
        except Exception as e:
            print("JM_DISCOVER: permanent-link failed:", repr(e), file=sys.stderr)

        # 2) 官方发布页：jmcomicgo.org 列出全部域名
        if not found:
            try:
                doms = JmModuleConfig.get_html_domain_all()
                for d in doms:
                    d = (d or '').strip()
                    if d and not d.lower().startswith('jm365'):
                        found.append(d)
                print("JM_DISCOVER: via pub-page ->", found, file=sys.stderr)
            except Exception as e:
                print("JM_DISCOVER: pub-page failed:", repr(e), file=sys.stderr)
    finally:
        socket.setdefaulttimeout(old_to)

    # 去重保序
    seen = set()
    result = []
    for d in found:
        dl = d.lower()
        if dl not in seen:
            seen.add(dl)
            result.append(d)
    return result


# ---------------------------------------------------------------------------
#  Shared helpers (used by both old and new entry points)
# ---------------------------------------------------------------------------

def _build_proxy_config(proxy_url: str = "") -> str:
    """Return (proxy, proxy_yaml_str)."""
    proxy = (proxy_url or '').strip()
    if not proxy:
        proxy = _detect_emulator_proxy()
    yaml_str = ''
    if proxy:
        yaml_str = """
      proxies:
        http: {proxy}
        https: {proxy}""".format(proxy=proxy)
    return proxy, yaml_str


def _build_option_text(output_dir: str, proxy_yaml: str,
                       domain_list: list = None) -> str:
    """Build the jmcomic option YAML string.

    注意：不再注入 `client.domain`（domain_list 参数保留仅为兼容旧调用）。
    jmcomic 2.7.12 起，API client 构造时会向配置的域名请求 /setting 校验
    （获取最新 APP_VERSION/图床），若把网页域名（如永久跳转解析出的
    comic18j-*.com）配进去会得到空响应并重试耗尽抛
    RequestRetryAllFailException。2.7.12 自带字节云 newsvr + /setting
    的域名自动更新机制，无需桥接层手动探测注入。
    """
    odir = output_dir.replace('\\', '/')
    return """
client:
  impl: api
  postman:
    type: requests
    meta_data:
      timeout: 30{proxy_yaml}

dir_rule:
  rule: Bd_Aid_{{Pindextitle}}
  base_dir: {output_dir}/downloads

plugins:
  after_album: []
""".format(output_dir=odir, proxy_yaml=proxy_yaml)


def _discover_domains_with_proxy(proxy: str) -> list:
    """Run domain discovery, optionally through proxy."""
    _proxy_env_saved = {}
    if proxy:
        for _k in ('http_proxy', 'https_proxy'):
            _proxy_env_saved[_k] = os.environ.get(_k)
            os.environ[_k] = proxy

    domain_list = []
    try:
        domain_list = _discover_jm_domains(proxy)
    finally:
        for _k, _v in _proxy_env_saved.items():
            if _v is None:
                os.environ.pop(_k, None)
            else:
                os.environ[_k] = _v
    return domain_list


def _remove_incomplete_webp(download_base: str):
    """
    断点续传预清理：删除"没有同名 jpg 的 webp"。

    jmcomic 的 download.cache 机制会跳过已存在的图片文件。上次下载
    被进程杀死时可能留下两类残图：
      - 已下载未解扰的 webp（无 jpg 对应）→ 删除，让本次重新下载并解扰；
      - 已解扰完成的 jpg（webp 已删）→ jmcomic 会重新下载 webp，
        本次解扰时覆盖 jpg，内容一致无影响。
    同时清除 0 字节文件（下载中途被杀留下的半截文件）。
    """
    if not os.path.isdir(download_base):
        return
    for root, _dirs, files in os.walk(download_base):
        for f in files:
            path = os.path.join(root, f)
            ext = os.path.splitext(f)[1].lower()
            try:
                if os.path.getsize(path) == 0 and ext in (
                        '.jpg', '.jpeg', '.png', '.webp', '.bmp'):
                    os.remove(path)
                    continue
                if ext == '.webp':
                    base = os.path.splitext(path)[0]
                    if not os.path.isfile(base + '.jpg'):
                        os.remove(path)
            except Exception:
                pass


def _dedupe_prefer_jpg(paths: list) -> list:
    """
    同名不同后缀（webp 与 jpg 并存）时只保留 jpg/png/bmp 等成品格式。
    目录里同时存在 webp(源)与 jpg(解扰成品)时，避免 PDF 重复页。
    """
    by_base = {}
    order = []
    for p in paths:
        base = os.path.splitext(p)[0]
        if base not in by_base:
            by_base[base] = p
            order.append(base)
        else:
            old = by_base[base]
            # 成品格式优先于 webp
            if old.lower().endswith('.webp') and not p.lower().endswith('.webp'):
                by_base[base] = p
    return [by_base[b] for b in order]


def _collect_images_from_photo(photo, download_base: str,
                               album_id: str = None,
                               photo_index: int = None) -> list:
    """
    Collect all downloaded image paths for a single photo/chapter.

    When page_arr is populated (full download_album flow), iterates
    the photo object directly.  When page_arr is None (selective
    download via get_album_detail), locates the chapter directory by
    matching the photo's title inside the album directory.
    """
    extensions = {'.jpg', '.jpeg', '.png', '.webp', '.bmp'}
    paths = []

    # Strategy 1: iterate photo object (full download_album path)
    try:
        for image in photo:
            path = getattr(image, 'save_path', None)
            if path and os.path.isfile(path):
                paths.append(path)
            elif path:
                base = os.path.splitext(path)[0]
                for ext in ('.jpg', '.jpeg', '.png'):
                    alt = base + ext
                    if os.path.isfile(alt):
                        paths.append(alt)
                        break
        if paths:
            return paths
    except Exception:
        pass

    # Strategy 2: locate chapter directory
    title = getattr(photo, 'title', None) or ''
    if album_id:
        album_dir = os.path.join(download_base, str(album_id))
        if os.path.isdir(album_dir):
            subdirs = sorted(os.listdir(album_dir))
            # 2a: try title match first
            if title:
                for dir_name in subdirs:
                    if title in dir_name or dir_name in title:
                        chapter_dir = os.path.join(album_dir, dir_name)
                        if os.path.isdir(chapter_dir):
                            for f in sorted(os.listdir(chapter_dir)):
                                if os.path.splitext(f)[1].lower() in extensions:
                                    paths.append(os.path.join(chapter_dir, f))
                            return _dedupe_prefer_jpg(paths)
            # 2b: title empty or no match — use index (jmcomic dirs are
            #     created in chapter order matching album enumeration)
            if photo_index is not None and photo_index < len(subdirs):
                chapter_dir = os.path.join(album_dir, subdirs[photo_index])
                if os.path.isdir(chapter_dir):
                    for f in sorted(os.listdir(chapter_dir)):
                        if os.path.splitext(f)[1].lower() in extensions:
                            paths.append(os.path.join(chapter_dir, f))
                    return _dedupe_prefer_jpg(paths)

    # Strategy 3: last resort — walk entire download_base
    for root, dirs, files in os.walk(download_base):
        dirs.sort()
        for f in sorted(files):
            if os.path.splitext(f)[1].lower() in extensions:
                paths.append(os.path.join(root, f))
    return _dedupe_prefer_jpg(paths)


# ---------------------------------------------------------------------------
#  Original entry point (single merged PDF — kept for backward compatibility)
# ---------------------------------------------------------------------------

def download_album_as_pdf(album_id: str, output_dir: str,
                          proxy_url: str = "") -> str:
    """
    Download a JM comic album and convert all images to a single PDF.
    Returns the path to the generated PDF file.

    :param proxy_url:  显式代理地址，如 http://127.0.0.1:7890 。
                        为空时退回 emulator 自动探测；仍为空则不使用代理(直连)。
    """
    os.makedirs(output_dir, exist_ok=True)

    try:
        import jmcomic
        from jmcomic.jm_client_interface import JmImageResp
        _install_jmcomic_api_guard()
    except Exception as _import_err:
        # Dump FULL details so we can see the real error in logcat
        import traceback as _tb
        _detail = _tb.format_exc()
        _crash_log = os.path.join(output_dir, "crash.log")
        try:
            with open(_crash_log, 'w', encoding='utf-8') as _f:
                _f.write("=== JMCOMIC IMPORT FAILED ===\n")
                _f.write(_detail)
                _f.write("\n=== sys.modules[curl_cffi] ===\n")
                _f.write(str(sys.modules.get("curl_cffi", "NOT FOUND")))
        except Exception:
            pass
        # Also print to stderr for logcat visibility
        print("CRITICAL: import jmcomic failed:\n" + _detail, file=sys.stderr)
        raise

    _image_meta = {}

    _orig_transfer_to = JmImageResp.transfer_to

    def _patched_transfer_to(self, path, scramble_id, decode_image=True, img_url=None):
        with open(path, 'wb') as f:
            f.write(self.content)
        if scramble_id is not None and img_url is not None:
            from jmcomic.jm_toolkit import JmImageTool
            _image_meta[path] = JmImageTool.get_num_by_url(scramble_id, img_url)

    JmImageResp.transfer_to = _patched_transfer_to

    # 代理优先级：用户显式代理 > emulator 自动探测 > 不使用代理(直连)
    proxy = (proxy_url or '').strip()
    if not proxy:
        proxy = _detect_emulator_proxy()
    proxy_yaml = ''
    if proxy:
        proxy_yaml = """
      proxies:
        http: {proxy}
        https: {proxy}""".format(proxy=proxy)

    # 若设置了代理，让域名自动探测也走代理（官方域名源可能也需要代理才能连通）
    _proxy_env_saved = {}
    if proxy:
        for _k in ('http_proxy', 'https_proxy'):
            _proxy_env_saved[_k] = os.environ.get(_k)
            os.environ[_k] = proxy

    # 域名解析：自动探测官方域名（jm365.work 永久跳转 / jmcomicgo.org 发布页）
    # 作为唯一机制；若两个官方源都不可达，则退回库内置默认域名+字节云自动更新。
    domain_list = []
    discover_src = 'default'
    if not domain_list:
        try:
            domain_list = _discover_jm_domains(proxy)
            discover_src = 'auto' if domain_list else 'default'
        finally:
            # 还原代理环境变量，避免影响后续下载逻辑
            for _k, _v in _proxy_env_saved.items():
                if _v is None:
                    os.environ.pop(_k, None)
                else:
                    os.environ[_k] = _v

    domain_yaml = ''
    if domain_list:
        lines = "\n".join("    - {}".format(d) for d in domain_list)
        domain_yaml = "\n  domain:\n{}".format(lines)

    print("JM_BRIDGE_CONFIG: proxy={!r} domain_source={} domains={}".format(
        proxy, discover_src, domain_list), file=sys.stderr)

    option_text = """
client:
  impl: api{domain_yaml}
  postman:
    type: requests
    meta_data:
      timeout: 30{proxy_yaml}

dir_rule:
  rule: Bd_Aid_{{Pindextitle}}
  base_dir: {output_dir}/downloads

plugins:
  after_album: []
""".format(output_dir=output_dir.replace('\\', '/'),
           proxy_yaml=proxy_yaml,
           domain_yaml=domain_yaml)

    option = jmcomic.create_option_by_str(option_text)
    album_id = str(album_id).strip()

    download_base = os.path.join(output_dir, "downloads")

    try:
        _write_progress(output_dir, "downloading", 0, 0, "下载图片中...")

        album, downloader = jmcomic.download_album(album_id, option)
        downloader.raise_if_has_exception()

        _write_progress(output_dir, "unscramble", 0, len(_image_meta), "解扰图片...")
        _unscramble_via_android(_image_meta, output_dir)

        # Collect images via album object hierarchy (album → photos → images),
        # which preserves chapter order even for multi-chapter comics.
        all_image_paths = _collect_images_from_album(album, download_base)

        if not all_image_paths:
            raise FileNotFoundError(
                "No images found for album_id={} in {}".format(album_id, download_base)
            )

        safe_title = _sanitize_filename(album.title)
        pdf_filename = "[JM{}] {}.pdf".format(album_id, safe_title)
        comic_dir = os.path.join(output_dir, album_id)
        os.makedirs(comic_dir, exist_ok=True)
        pdf_path = os.path.join(comic_dir, pdf_filename)
        _write_comic_info(comic_dir, album_id, album.title)

        _images_to_pdf(all_image_paths, pdf_path, output_dir)

        if not os.path.exists(pdf_path):
            raise FileNotFoundError("PDF not generated: " + pdf_path)

        _write_progress(output_dir, "done", 0, 0, "")
        return pdf_path

    finally:
        try:
            JmImageResp.transfer_to = _orig_transfer_to
        except Exception:
            pass
        # Delete progress file
        try:
            os.remove(os.path.join(output_dir, "progress.json"))
        except Exception:
            pass
        _cleanup_dir(download_base)


def _unscramble_via_android(image_meta: dict, output_dir: str):
    """
    Unscramble WebP images using Android's Bitmap + Canvas API.
    Reorders horizontal strips in-place, saves as JPEG.
    """
    from android.graphics import (
        BitmapFactory, Bitmap, Canvas, Paint, Rect,
    )

    total = len(image_meta)
    for idx, (filepath, num) in enumerate(image_meta.items()):
        if not os.path.exists(filepath):
            continue

        _write_progress(output_dir, "unscramble", idx + 1, total,
                        "解扰 {}/{}".format(idx + 1, total))

        bitmap = BitmapFactory.decodeFile(filepath)
        if bitmap is None:
            print("unscramble_fail: decode failed for {}".format(filepath))
            continue

        w = bitmap.getWidth()
        h = bitmap.getHeight()

        if num <= 1:
            _save_bitmap_as_jpeg(bitmap, filepath)
            continue

        out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        canvas = Canvas(out)
        paint = Paint()

        over = h % num
        for i in range(num):
            move = int(h / num)
            y_src = h - (move * (i + 1)) - over
            y_dst = move * i
            if i == 0:
                move += over
            else:
                y_dst += over

            src_rect = Rect(0, y_src, w, y_src + move)
            dst_rect = Rect(0, y_dst, w, y_dst + move)
            canvas.drawBitmap(bitmap, src_rect, dst_rect, paint)

        bitmap.recycle()
        _save_bitmap_as_jpeg(out, filepath)
        out.recycle()
        print("unscramble: {} num={} ({}x{})".format(
            os.path.basename(filepath), num, w, h))


def _save_bitmap_as_jpeg(bitmap, webp_filepath: str):
    """Save an Android Bitmap as JPEG alongside the original file path."""
    from android.graphics import Bitmap
    from java.io import FileOutputStream

    jpg_path = webp_filepath[:-5] + '.jpg' if webp_filepath.endswith('.webp') else webp_filepath + '.jpg'
    stream = FileOutputStream(jpg_path)
    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, stream)
    stream.close()
    # Remove original scrambled WebP
    try:
        os.remove(webp_filepath)
    except Exception:
        pass


def _collect_images_from_album(album, download_base: str) -> list:
    """
    Collect all downloaded image paths from the album object, in chapter order.

    Iterates album → photos (chapters) → images, using each image's
    ``save_path`` (set by jmcomic's downloader). Images are ordered by
    chapter then by filename within each chapter.

    Returns a flat list of absolute file paths ready for PDF composition.
    """
    extensions = {'.jpg', '.jpeg', '.png', '.webp', '.bmp'}
    all_paths = []
    for photo in album:
        for image in photo:
            path = getattr(image, 'save_path', None)
            if path and os.path.isfile(path):
                all_paths.append(path)
            else:
                # Fallback: search download_base for matching filename
                fname = getattr(image, 'filename', '') or getattr(image, 'img_file_name', '')
                if fname:
                    for root, _dirs, files in os.walk(download_base):
                        if fname in files:
                            all_paths.append(os.path.join(root, fname))
                            break

    if not all_paths:
        # Last resort: walk the download tree (old behaviour)
        for root, dirs, files in os.walk(download_base):
            dirs.sort()
            for f in sorted(files):
                if os.path.splitext(f)[1].lower() in extensions:
                    all_paths.append(os.path.join(root, f))

    return _dedupe_prefer_jpg(all_paths)


def _decode_image_via_android(filepath: str):
    """
    Use Android's native BitmapFactory to decode an image file.
    Falls back to JPEG re-encoding so Pillow can read it.
    Returns a path to a Pillow-compatible JPEG file.
    """
    from android.graphics import BitmapFactory, Bitmap
    from java.io import FileOutputStream

    # Decode using Android (supports WebP, JPEG, PNG, GIF, BMP natively)
    bitmap = BitmapFactory.decodeFile(filepath)
    if bitmap is None:
        raise RuntimeError("Android BitmapFactory could not decode: " + filepath)

    # Re-encode as JPEG (lossy but universally supported)
    jpeg_path = filepath + ".android_decode.jpg"
    stream = FileOutputStream(jpeg_path)
    try:
        bitmap.compress(Bitmap.CompressFormat.JPEG, 92, stream)
    finally:
        stream.close()
        bitmap.recycle()

    return jpeg_path


def _images_to_pdf(image_paths: list, output_pdf: str, output_dir: str):
    """
    Convert a list of image paths into a single PDF.
    Uses Pillow for JPEG/PNG, and Android BitmapFactory for WebP.
    """
    from PIL import Image, features

    webp_supported = features.check("webp")
    total = len(image_paths)
    image_objects = []
    skipped = []
    android_temp_files = []

    for idx, path in enumerate(image_paths):
        _write_progress(output_dir, "pdf", idx + 1, total,
                        "合成PDF {}/{}".format(idx + 1, total))

        try:
            img = Image.open(path)
            img.load()
        except Exception as e:
            # If Pillow can't read it, try Android BitmapFactory
            try:
                jpeg_path = _decode_image_via_android(path)
                android_temp_files.append(jpeg_path)
                img = Image.open(jpeg_path)
                img.load()
                print("android_decode: {} -> JPEG ({}x{})".format(
                    path, img.width, img.height))
            except Exception as e2:
                skipped.append(path)
                try:
                    with open(path, 'rb') as f:
                        header = f.read(12)
                    print("skip: {} reason=Pillow:'{}' Android:'{}' header={!r}".format(
                        path, str(e), str(e2), header[:12]))
                except Exception:
                    print("skip: {} {}".format(path, str(e2)))
                continue

        try:
            # Convert to RGB if necessary
            if img.mode in ('RGBA', 'P', 'LA'):
                rgb_img = Image.new('RGB', img.size, (255, 255, 255))
                if img.mode == 'P':
                    img = img.convert('RGBA')
                rgb_img.paste(img, mask=img.split()[-1] if img.mode in ('RGBA', 'LA') else None)
                img.close()
                img = rgb_img
            elif img.mode != 'RGB':
                converted = img.convert('RGB')
                img.close()
                img = converted
            image_objects.append(img)
        except Exception as e:
            skipped.append(path)
            print("skip: {} (convert) {}".format(path, str(e)))

    # Clean up temp files
    for tmp in android_temp_files:
        try:
            os.remove(tmp)
        except Exception:
            pass

    if not image_objects:
        if skipped:
            raise RuntimeError(
                "no valid images to convert to PDF. {} files skipped (first: {}). "
                "WebP support: {}".format(len(skipped), skipped[0], webp_supported)
            )
        raise RuntimeError("no valid images to convert to PDF")

    # Save the first image, append the rest
    first = image_objects[0]
    rest = image_objects[1:]
    first.save(
        output_pdf,
        "PDF",
        save_all=True,
        append_images=rest,
        resolution=100.0,
    )


def _sanitize_filename(name: str) -> str:
    """Remove characters that are invalid in filenames."""
    name = name.strip()
    name = re.sub(r'[\\/:*?"<>|]', '', name)
    if not name:
        return "unknown"
    # 文件系统单文件名上限是 255 字节（不是字符）。中文等 CJK 每字占
    # 3 字节，按字符截断会超限导致 Errno 36 (File name too long)。
    # 这里按 UTF-8 字节截到 160 字节，给 "[JM{id}] NNN_" 前缀与 ".pdf"
    # 后缀留足余量。
    b = name.encode('utf-8')
    if len(b) > 160:
        b = b[:160]
        name = b.decode('utf-8', errors='ignore').rstrip()
    return name


def _cleanup_dir(dir_path: str):
    """Safely remove a directory and all its contents."""
    try:
        if os.path.isdir(dir_path):
            shutil.rmtree(dir_path, ignore_errors=True)
    except Exception as e:
        print("cleanup warning: " + str(e))


def get_pdf_path(album_id: str, output_dir: str,
                 proxy_url: str = "") -> str:
    """
    Entry point called from Kotlin via Chaquopy.
    Returns a JSON string with the result.

    :param proxy_url:  显式代理地址(可选)。为空时退回 emulator 探测/直连。

    On success: {"success": true, "pdf_path": "/path/to/file.pdf"}
    On failure: {"success": false, "error": "...", "user_message": "中文提示", "traceback": "..."}
    """
    try:
        pdf_path = download_album_as_pdf(album_id, output_dir,
                                         proxy_url=proxy_url)
        return json.dumps({"success": True, "pdf_path": pdf_path})
    except Exception as e:
        # 构建技术错误信息（仅用于日志）
        err_type = type(e).__name__
        err_msg = str(e) if str(e) else "(无详细信息)"

        # 遍历异常链
        cause = e.__cause__
        chain = ""
        while cause is not None:
            chain += "\n由以下引发: {}: {}".format(type(cause).__name__, cause)
            cause = cause.__cause__

        buf = io.StringIO()
        traceback.print_exc(file=buf)
        full_tb = buf.getvalue()

        # 技术错误摘要
        formatted = "[{}] {}{}\n\n{}".format(err_type, err_msg, chain, full_tb)
        print("JM_BRIDGE_ERROR: " + formatted, file=sys.stderr)

        # 中文用户友好消息
        user_message = _translate_error(e)

        return json.dumps({
            "success": False,
            "error": "[{}] {}{}".format(err_type, err_msg, chain),
            "user_message": user_message,
            "traceback": full_tb,
        })


# ---------------------------------------------------------------------------
#  v1.2: Chapter-aware functions
# ---------------------------------------------------------------------------

_jm_api_guard_installed = False

def _install_jmcomic_api_guard():
    """
    安装「空结果域名守卫」补丁（2026-12-03 网站侧故障修复）。

    背景：API 域名自动更新后，域名列表首位（如 www.cdnutc.club）可能
    是「病态节点」——HTTP 200 但 /chapter 返回 images: []（空图片列表）。
    jmcomic 2.7.12 的域名降级只认异常（非200/超时等），200+空数据不会
    触发轮换，导致 app 每次都打到病态节点、下载 0 张图。

    方案：monkey-patch JmApiClient.get_photo_detail / get_album_detail，
    返回结果为 0 图片/0 章节时，把当前节点挪到域名列表末尾并重试，
    直到拿到非空结果或所有域名轮完。类级别补丁对桥接层、下载器内部
    创建的 client 都生效；域名列表是模块级共享对象，降级对全进程有效。
    """
    global _jm_api_guard_installed
    if _jm_api_guard_installed:
        return
    _jm_api_guard_installed = True

    try:
        from jmcomic.jm_client_impl import JmApiClient

        _orig_get_photo_detail = JmApiClient.get_photo_detail
        _orig_get_album_detail = JmApiClient.get_album_detail

        def _guard_current_domain(client):
            """返回当前请求实际会选用的域名（与库内 _pick_domain 一致）。"""
            dl = getattr(client, 'domain_list', None)
            if not dl:
                return None
            try:
                return client._pick_domain(dl)
            except Exception:
                return dl[0]

        def _guard_demote_domain(client, domain):
            """把病态域名挪到列表末尾（域名列表是共享对象，全进程生效）。"""
            try:
                from jmcomic.jm_config import JmModuleConfig
                lists = [
                    getattr(client, 'domain_list', None),
                    getattr(JmModuleConfig, 'DOMAIN_API_UPDATED_LIST', None),
                    getattr(JmModuleConfig, 'DOMAIN_API_LIST', None),
                ]
                seen = set()
                for lst in lists:
                    if (isinstance(lst, list) and domain in lst
                            and lst[0] != domain and id(lst) not in seen):
                        seen.add(id(lst))
                        lst.remove(domain)
                        lst.append(domain)
            except Exception:
                pass

        def _checked_get_photo_detail(self, photo_id, fetch_album=True,
                                      fetch_scramble_id=True, _attempt=0):
            detail = _orig_get_photo_detail(self, photo_id, fetch_album,
                                            fetch_scramble_id)
            if _attempt >= 8 or len(detail) > 0:
                return detail
            domain = _guard_current_domain(self)
            if domain is None:
                return detail
            print("JM_API_GUARD: photo {} 空图片 via {} -> 换域名重试({})".format(
                photo_id, domain, _attempt + 1), file=sys.stderr)
            _guard_demote_domain(self, domain)
            return _checked_get_photo_detail(self, photo_id, fetch_album,
                                             fetch_scramble_id, _attempt + 1)

        def _checked_get_album_detail(self, album_id, allow_redirect=True,
                                      _attempt=0):
            album = _orig_get_album_detail(self, album_id, allow_redirect)
            if _attempt >= 8 or len(album) > 0:
                return album
            domain = _guard_current_domain(self)
            if domain is None:
                return album
            print("JM_API_GUARD: album {} 空章节 via {} -> 换域名重试({})".format(
                album_id, domain, _attempt + 1), file=sys.stderr)
            _guard_demote_domain(self, domain)
            return _checked_get_album_detail(self, album_id, allow_redirect,
                                             _attempt + 1)

        JmApiClient.get_photo_detail = _checked_get_photo_detail
        JmApiClient.get_album_detail = _checked_get_album_detail
        print("JM_API_GUARD: installed", file=sys.stderr)
    except Exception as e:
        print("JM_API_GUARD: install failed: {}".format(repr(e)), file=sys.stderr)


def _get_jm_client(option):
    """
    Try multiple strategies to extract an API client from a JmOption.
    Returns a client object with ``get_album_detail(album_id)``.
    """
    # Strategy 1: explicit build methods (most reliable)
    for method in ('new_jm_client', 'build_jm_client', 'new_client',
                   'build_client', '_build_client'):
        fn = getattr(option, method, None)
        if callable(fn):
            try:
                obj = fn()
                # Check the CLASS, not the instance (jmcomic objects have
                # custom __getattr__ that makes hasattr unreliable).
                if hasattr(type(obj), 'get_album_detail'):
                    return obj
            except Exception:
                pass

    # Strategy 2: direct property, but verify on type() to avoid
    # false positives from jmcomic's dict-like __getattr__.
    for attr in ('client', '_client'):
        obj = getattr(option, attr, None)
        if obj is not None and hasattr(type(obj), 'get_album_detail'):
            return obj

    # Strategy 3: manual construction via JmModuleConfig
    try:
        from jmcomic.jm_config import JmModuleConfig
        # JmModuleConfig.CLASS_CLIENT maps impl name → class
        # (2.7.12 起改名为 REGISTRY_CLIENT，两个都试)
        impl = getattr(option, '_client_impl', None) or 'api'
        cls_map = getattr(JmModuleConfig, 'CLASS_CLIENT', None) \
            or getattr(JmModuleConfig, 'REGISTRY_CLIENT', {})
        client_cls = cls_map.get(impl)
        if client_cls is not None:
            postman = getattr(option, '_postman', None)
            client = client_cls(postman=postman)
            return client
    except Exception:
        pass

    raise RuntimeError(
        "Cannot create JM API client from option. "
        "Available attrs: {}".format(
            [a for a in dir(option) if 'client' in a.lower() or 'build' in a.lower()]
        )
    )


def _unscramble_cover(filepath: str, num: int, out_jpg_path: str) -> bool:
    """
    Unscramble a single cover image via Android Bitmap + Canvas,
    save as JPEG. Mirrors _unscramble_via_android's strip-reorder logic.
    Returns True on success.
    """
    try:
        from android.graphics import BitmapFactory, Bitmap, Canvas, Paint, Rect
        from java.io import FileOutputStream

        bitmap = BitmapFactory.decodeFile(filepath)
        if bitmap is None:
            return False

        w = bitmap.getWidth()
        h = bitmap.getHeight()
        if num <= 1:
            out = bitmap
        else:
            out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            canvas = Canvas(out)
            paint = Paint()
            over = h % num
            for i in range(num):
                move = int(h / num)
                y_src = h - (move * (i + 1)) - over
                y_dst = move * i
                if i == 0:
                    move += over
                else:
                    y_dst += over
                src_rect = Rect(0, y_src, w, y_src + move)
                dst_rect = Rect(0, y_dst, w, y_dst + move)
                canvas.drawBitmap(bitmap, src_rect, dst_rect, paint)
            bitmap.recycle()

        stream = FileOutputStream(out_jpg_path)
        try:
            out.compress(Bitmap.CompressFormat.JPEG, 90, stream)
        finally:
            stream.close()
            if out is not bitmap:
                out.recycle()
            elif num <= 1:
                bitmap.recycle()
        return True
    except Exception as e:
        print("JM_COVER: unscramble failed: {}".format(repr(e)), file=sys.stderr)
        return False


def _fetch_album_cover(client, album, proxy: str, covers_dir: str) -> str:
    """
    Fetch the first image of the first chapter as the cover, unscramble it,
    and cache it to covers_dir/{album_id}.jpg.

    Returns the saved file path, or '' on any failure (callers degrade
    gracefully to a placeholder).
    """
    if not covers_dir:
        return ''
    album_id = str(getattr(album, 'album_id', ''))
    try:
        episode_list = getattr(album, 'episode_list', None) or []
        if not episode_list:
            return ''
        first_photo_id = episode_list[0][0]

        # 第一章详情：page_arr / data_original_domain / scramble_id
        photo = client.get_photo_detail(first_photo_id, fetch_album=False)

        # data_original_0 是第一张图标签的完整 URL（自带 ?v= 参数，
        # 没有该参数 CDN 会返回空数据）；缺失时退回遍历拼接的 URL。
        img_url = getattr(photo, 'data_original_0', None) \
            or getattr(next(iter(photo), None), 'img_url', '') \
            or ''
        if not img_url:
            return ''

        import requests
        headers = {
            'User-Agent': ('Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 '
                           '(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36'),
            'Referer': 'https://' + (_host_of(img_url) or '18comic.org'),
        }
        proxies = {'http': proxy, 'https': proxy} if proxy else None
        r = requests.get(img_url, headers=headers, proxies=proxies, timeout=25)
        if r.status_code != 200 or not r.content:
            return ''
        # 校验确实是图片（部分 CDN 可能返回 HTML 拦截页）
        if not (r.content.startswith(b'\xff\xd8')          # JPEG
                or r.content.startswith(b'\x89PNG')        # PNG
                or r.content.startswith(b'RIFF')):         # WebP
            print("JM_COVER: not an image ({!r}): {}".format(
                r.content[:16], img_url), file=sys.stderr)
            return ''

        os.makedirs(covers_dir, exist_ok=True)
        tmp_path = os.path.join(covers_dir, '{}.tmp'.format(album_id))
        with open(tmp_path, 'wb') as f:
            f.write(r.content)

        # 解扰（复用下载主流程同一套算法）
        from jmcomic.jm_toolkit import JmImageTool
        num = JmImageTool.get_num_by_url(getattr(photo, 'scramble_id', ''), img_url)

        out_path = os.path.join(covers_dir, '{}.jpg'.format(album_id))
        if not _unscramble_cover(tmp_path, num, out_path):
            return ''

        try:
            os.remove(tmp_path)
        except Exception:
            pass
        print("JM_COVER: saved {} (chapter1 page1, num={})".format(out_path, num),
              file=sys.stderr)
        return out_path
    except Exception as e:
        print("JM_COVER: fetch failed for {}: {}".format(album_id, repr(e)),
              file=sys.stderr)
        return ''


def get_album_info(album_id: str, proxy_url: str = "", covers_dir: str = "") -> str:
    """
    Fetch album metadata (title + chapter list) WITHOUT downloading images.

    Returns JSON:
      {"success": true, "title": "...", "author": "...", "tags": [...],
       "page_count": 123,
       "chapters": [{"index":0,"title":"..."}, ...],
       "cover_path": "/path/to/cover.jpg"}   (cover_path may be '')
      {"success": false, "error": "...", "user_message": "..."}
    """
    try:
        import jmcomic
        from jmcomic.jm_client_interface import JmImageResp
        _install_jmcomic_api_guard()
    except Exception as _import_err:
        import traceback as _tb
        _full_tb = _tb.format_exc()
        print("JM_IMPORT_FAIL: " + _full_tb, file=sys.stderr)
        return json.dumps({
            "success": False,
            "error": "import failed: {}".format(_import_err),
            "user_message": "模块加载失败",
            "traceback": _full_tb,
        })

    # Build option (no output_dir needed — we're not downloading)
    import tempfile
    tmp_dir = tempfile.mkdtemp(prefix='jm_meta_')
    try:
        proxy, proxy_yaml = _build_proxy_config(proxy_url)
        option_text = _build_option_text(tmp_dir, proxy_yaml)
        option = jmcomic.create_option_by_str(option_text)

        client = _get_jm_client(option)
        album_id = str(album_id).strip()
        album = client.get_album_detail(album_id)

        chapters = []
        for i, photo in enumerate(album):
            title = (getattr(photo, 'title', None) or '第{}章'.format(i + 1)).strip()
            chapters.append({"index": i, "title": title})

        cover_path = _fetch_album_cover(client, album, proxy, covers_dir)

        # 元信息（作者/标签/页数），防御式取值兼容不同 jmcomic 版本
        authors = [str(a) for a in (getattr(album, 'authors', None) or []) if a]
        tags = [str(t) for t in (getattr(album, 'tags', None) or []) if t]
        page_count = int(getattr(album, 'page_count', 0) or 0)

        return json.dumps({
            "success": True,
            "title": album.title or '',
            "author": ', '.join(authors),
            "tags": tags,
            "page_count": page_count,
            "chapters": chapters,
            "cover_path": cover_path or '',
        }, ensure_ascii=False)
    finally:
        _cleanup_dir(tmp_dir)


def _download_album_images(album_id, output_dir, proxy_url):
    """
    Download + unscramble ALL images for an album.
    Used by the legacy single-chapter / merged-PDF path.
    Returns (album, download_base).
    """
    proxy, proxy_yaml = _build_proxy_config(proxy_url)
    option_text = _build_option_text(output_dir, proxy_yaml)

    print("JM_BRIDGE_CONFIG: proxy={!r}".format(proxy), file=sys.stderr)

    import jmcomic
    from jmcomic.jm_client_interface import JmImageResp
    _install_jmcomic_api_guard()

    _image_meta = {}
    _orig_transfer_to = JmImageResp.transfer_to

    def _patched_transfer_to(self, path, scramble_id, decode_image=True, img_url=None):
        with open(path, 'wb') as f:
            f.write(self.content)
        if scramble_id is not None and img_url is not None:
            from jmcomic.jm_toolkit import JmImageTool
            _image_meta[path] = JmImageTool.get_num_by_url(scramble_id, img_url)

    JmImageResp.transfer_to = _patched_transfer_to

    try:
        option = jmcomic.create_option_by_str(option_text)
        album_id = str(album_id).strip()

        # "下载图片中" is more accurate — download_album does both
        # API fetch + image download in one call.
        _write_progress(output_dir, "downloading", 0, 0, "下载图片中...")

        album, downloader = jmcomic.download_album(album_id, option)
        downloader.raise_if_has_exception()

        _write_progress(output_dir, "unscramble", 0, len(_image_meta), "解扰图片...")
        _unscramble_via_android(_image_meta, output_dir)

        download_base = os.path.join(output_dir, "downloads")
        # 断点续传预清理（与选择性下载路径一致）
        _remove_incomplete_webp(download_base)
        return album, download_base
    finally:
        try:
            JmImageResp.transfer_to = _orig_transfer_to
        except Exception:
            pass


def _get_jm_downloader(option, client):
    """Try to create a JM downloader from option, using the given client."""
    for method in ('new_jm_downloader', 'build_jm_downloader',
                   'new_downloader', 'build_downloader',
                   '_build_downloader'):
        fn = getattr(option, method, None)
        if callable(fn):
            try:
                obj = fn(client) if client is not None else fn()
                if hasattr(type(obj), 'download_photo'):
                    return obj
            except Exception:
                pass

    # fallback: try without client arg
    for method in ('new_jm_downloader', 'build_jm_downloader',
                   'new_downloader', 'build_downloader'):
        fn = getattr(option, method, None)
        if callable(fn):
            try:
                obj = fn()
                if hasattr(type(obj), 'download_photo'):
                    return obj
            except Exception:
                pass

    raise RuntimeError(
        "Cannot create JM downloader from option. "
        "Methods tried: {}".format(
            [a for a in dir(option) if 'download' in a.lower() or 'build' in a.lower()]
        )
    )


def _download_selected_photos(album_id, selected_set, output_dir, proxy_url):
    """
    Download + unscramble ONLY the selected photos (chapters).

    Uses the jmcomic API client to get album detail, then downloads
    each selected photo individually via the downloader.

    Returns (album, download_base, total_downloaded).
    """
    proxy, proxy_yaml = _build_proxy_config(proxy_url)
    option_text = _build_option_text(output_dir, proxy_yaml)

    print("JM_BRIDGE_CONFIG: proxy={!r}".format(proxy), file=sys.stderr)

    import jmcomic
    from jmcomic.jm_client_interface import JmImageResp
    _install_jmcomic_api_guard()

    option = jmcomic.create_option_by_str(option_text)
    client = _get_jm_client(option)
    _debug_log(output_dir, "client_ok: type={}".format(type(client).__name__))
    album = client.get_album_detail(str(album_id).strip())
    _debug_log(output_dir, "album_ok: title={!r} chapters={}".format(
        album.title, len(list(album))))

    # ---- Patch transfer_to to capture scramble metadata ----
    _image_meta = {}
    _orig_transfer_to = JmImageResp.transfer_to

    def _patched_transfer_to(self, path, scramble_id, decode_image=True, img_url=None):
        with open(path, 'wb') as f:
            f.write(self.content)
        if scramble_id is not None and img_url is not None:
            from jmcomic.jm_toolkit import JmImageTool
            _image_meta[path] = JmImageTool.get_num_by_url(scramble_id, img_url)

    JmImageResp.transfer_to = _patched_transfer_to

    try:
        photos_to_dl = [(i, photo) for i, photo in enumerate(album)
                        if i in selected_set]
        total_to_dl = len(photos_to_dl)
        download_base = os.path.join(output_dir, "downloads")

        # 断点续传预清理：删掉上次被杀留下的未解扰残图，
        # 已完成的图片（有 jpg）会被 jmcomic cache 跳过，不重复走网络。
        _remove_incomplete_webp(download_base)

        # ---- Download selected photos only ----
        if total_to_dl == 0:
            return album, download_base

        # Use option.download_photo() (jmcomic 2.7.2 exposes this directly on
        # JmOption as a convenience wrapper around the internal downloader).
        for idx, (photo_idx, photo) in enumerate(photos_to_dl):
            title = (getattr(photo, 'title', None) or '第{}章'.format(photo_idx + 1))
            _write_progress(output_dir, "downloading", idx + 1, total_to_dl,
                            "下载 {}/{}: {}".format(idx + 1, total_to_dl, title))
            try:
                # option.download_photo() takes a photo_id string, not a
                # photo object (jmcomic 2.7.2: jm_option.py:596).
                option.download_photo(photo.id)
            except Exception as e:
                _debug_log(output_dir,
                           "download_photo_fail: chapter={} id={} title={!r} err={}".format(
                               photo_idx, getattr(photo, 'id', '?'), title, e))
                raise

        # ---- Unscramble downloaded images ----
        if _image_meta:
            _write_progress(output_dir, "unscramble", 0, len(_image_meta),
                            "解扰 {} 张图...".format(len(_image_meta)))
            _unscramble_via_android(_image_meta, output_dir)

        return album, download_base
    finally:
        try:
            JmImageResp.transfer_to = _orig_transfer_to
        except Exception:
            pass


def download_selected_chapters(album_id: str, selected_indices_json: str,
                               output_dir: str,
                               proxy_url: str = "") -> str:
    """
    Download ONLY the selected chapters and generate per-chapter PDFs.

    :param selected_indices_json: JSON-encoded list of int, e.g. "[0, 2, 5]"
    :returns JSON: {"success": true, "pdfs": [{"chapter_index":0,
                    "chapter_title":"...", "pdf_path":"..."}, ...]}
    """
    os.makedirs(output_dir, exist_ok=True)
    selected_set = set(int(i) for i in json.loads(selected_indices_json))

    if not selected_set:
        return json.dumps({
            "success": False,
            "error": "No chapters selected",
            "user_message": "未选择章节",
        })

    try:
        album, download_base = _download_selected_photos(
            album_id, selected_set, output_dir, proxy_url)
    except Exception as e:
        # Fallback: if selective download fails (e.g. downloader API
        # doesn't match), try the full download path.
        import traceback as _tb2
        _msg = "JM_SELECTIVE_FALLBACK: {}\n{}".format(e, _tb2.format_exc())
        # Log to file (stderr may not reach logcat on this device)
        try:
            with open(os.path.join(output_dir, "debug.log"), 'a') as _df:
                _df.write(_msg)
        except Exception:
            pass
        print(_msg, file=sys.stderr)
        try:
            album, download_base = _download_album_images(
                album_id, output_dir, proxy_url)
        except Exception as e2:
            return json.dumps({
                "success": False,
                "error": str(e2),
                "user_message": _translate_error(e2),
            })

    # ---- Generate per-chapter PDFs for selected chapters ----
    pdfs = []
    total = len(selected_set)
    done = 0
    dl_idx = 0  # maps to download directory order, not album index

    for i, photo in enumerate(album):
        if i not in selected_set:
            continue

        done += 1
        chapter_title = (getattr(photo, 'title', None)
                         or '第{}章'.format(i + 1)).strip()
        safe_chapter = _sanitize_filename(chapter_title)
        pdf_name = "[JM{}] {:03d}_{}.pdf".format(
            album_id, i + 1, safe_chapter)
        comic_dir = os.path.join(output_dir, album_id)
        os.makedirs(comic_dir, exist_ok=True)
        pdf_path = os.path.join(comic_dir, pdf_name)
        _write_comic_info(comic_dir, album_id, album.title)

        _write_progress(output_dir, "pdf", done, total,
                        "合成PDF {}/{}: {}".format(done, total, chapter_title))

        try:
            chapter_images = _collect_images_from_photo(
                photo, download_base, album_id=str(album_id), photo_index=dl_idx)
            dl_idx += 1
            if not chapter_images:
                pdfs.append({
                    "chapter_index": i,
                    "chapter_title": chapter_title,
                    "pdf_path": None,
                    "error": "无图片",
                })
                continue

            _images_to_pdf(chapter_images, pdf_path, output_dir)
            pdfs.append({
                "chapter_index": i,
                "chapter_title": chapter_title,
                "pdf_path": pdf_path,
            })
        except Exception as e:
            pdfs.append({
                "chapter_index": i,
                "chapter_title": chapter_title,
                "pdf_path": None,
                "error": str(e),
            })

    # Cleanup
    _cleanup_dir(download_base)
    try:
        os.remove(os.path.join(output_dir, "progress.json"))
    except Exception:
        pass

    return json.dumps({"success": True, "pdfs": pdfs}, ensure_ascii=False)
