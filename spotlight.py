import ast
from array import array
import heapq
import http.client
import json
import math
import operator
import os
import platform
import queue
import re
import socket
import sqlite3
import ssl
import string
import subprocess
import threading
import time
import tkinter as tk
import tkinter.font as tkfont
import urllib.error
import urllib.parse
import urllib.request
import webbrowser
from contextlib import closing
from pathlib import Path
from tkinter import ttk
from typing import Callable, NamedTuple

OS_NAME = platform.system()
HOME_DIR = str(Path.home())
PATH_SEP = os.sep
WORD_BOUNDARIES = frozenset(" ._-" + PATH_SEP)
APP_EXTENSIONS = (".app", ".exe", ".lnk", ".desktop")

FUZZY_CHARS = frozenset(string.ascii_lowercase + string.digits)
_WORD_SPLIT = re.compile(r"[ ._\-]+")
_NONZERO_BYTE = re.compile(rb"[^\x00]")

CRAWLER_THREADS = min(16, (os.cpu_count() or 4) * 2)

SETTINGS_PATH = Path(__file__).resolve().with_name("settings.conf")
DEFAULT_SETTINGS = {
    "MAX_RESULTS": 60,
    "VISIBLE_ROWS": 9,
    "CANDIDATE_CAP": 20_000,
    "SEARCH_CHUNK_SIZE": 100_000,
    "MIN_FUZZY_CHARS": 3,
    "FUZZY_FALLBACK": True,
    "GRAM_SIZE": 3,
    "SHORT_TOP_K": 60,
    "SHORT_HEAP_SIZE": 90,
    "DEBOUNCE_DELAY_MS": 25,
    "SLOW_LOOKUP_DELAY_MS": 450,
    "UI_POLL_INTERVAL_MS": 30,
    "AUTO_REINDEX_MS": 15 * 60 * 1000,
    "WINDOW_WIDTH": 780,
    "MAX_MATH_CHARS": 200,
    "MAX_EXPONENT": 10_000,
    "MAX_FACTORIAL": 500,
    "WEB_TIMEOUT_S": 6,
    "ANSWER_MAX_CHARS": 400,
    "USER_AGENT": "pyspotlight/1.0 (local desktop launcher)",
}


def load_settings() -> dict:
    settings = dict(DEFAULT_SETTINGS)
    if SETTINGS_PATH.exists():
        try:
            with SETTINGS_PATH.open("r", encoding="utf-8") as settings_file:
                file_settings = json.load(settings_file)
        except (OSError, json.JSONDecodeError) as exc:
            raise RuntimeError(f"Could not load settings from {SETTINGS_PATH}: {exc}") from exc
        if not isinstance(file_settings, dict):
            raise RuntimeError(f"Settings file must contain a JSON object: {SETTINGS_PATH}")
        settings.update(file_settings)

    for key, default_value in DEFAULT_SETTINGS.items():
        value = settings[key]
        if isinstance(default_value, bool):
            valid = isinstance(value, bool)
        elif isinstance(default_value, int):
            valid = isinstance(value, int) and not isinstance(value, bool)
        else:
            valid = isinstance(value, str)
        if not valid:
            raise RuntimeError(f"Invalid value for {key} in {SETTINGS_PATH}")
    return settings


SETTINGS = load_settings()
MAX_RESULTS = SETTINGS["MAX_RESULTS"]
VISIBLE_ROWS = SETTINGS["VISIBLE_ROWS"]
CANDIDATE_CAP = SETTINGS["CANDIDATE_CAP"]
SEARCH_CHUNK_SIZE = SETTINGS["SEARCH_CHUNK_SIZE"]
MIN_FUZZY_CHARS = SETTINGS["MIN_FUZZY_CHARS"]
FUZZY_FALLBACK = SETTINGS["FUZZY_FALLBACK"]
GRAM_SIZE = SETTINGS["GRAM_SIZE"]
SHORT_TOP_K = SETTINGS["SHORT_TOP_K"]
SHORT_HEAP_SIZE = SETTINGS["SHORT_HEAP_SIZE"]
DEBOUNCE_DELAY_MS = SETTINGS["DEBOUNCE_DELAY_MS"]
SLOW_LOOKUP_DELAY_MS = SETTINGS["SLOW_LOOKUP_DELAY_MS"]
UI_POLL_INTERVAL_MS = SETTINGS["UI_POLL_INTERVAL_MS"]
AUTO_REINDEX_MS = SETTINGS["AUTO_REINDEX_MS"]
WINDOW_WIDTH = SETTINGS["WINDOW_WIDTH"]
MAX_MATH_CHARS = SETTINGS["MAX_MATH_CHARS"]
MAX_EXPONENT = SETTINGS["MAX_EXPONENT"]
MAX_FACTORIAL = SETTINGS["MAX_FACTORIAL"]
WEB_TIMEOUT_S = SETTINGS["WEB_TIMEOUT_S"]
ANSWER_MAX_CHARS = SETTINGS["ANSWER_MAX_CHARS"]
USER_AGENT = SETTINGS["USER_AGENT"]

IGNORED_DIR_NAMES = frozenset({
    ".git", ".svn", ".hg",
    ".cache", ".trash", ".npm",
    ".venv", "venv", "node_modules", "__pycache__", "site-packages",
    "appdata", "$recycle.bin", "system volume information", "windows.old",
})

FileEntry = tuple[str, str, bool]
SearchHit = tuple[str, bool]

def get_ignored_paths() -> frozenset[str]:
    if OS_NAME == "Windows":
        raw_paths = [os.environ.get("SystemRoot", r"C:\Windows")]
    elif OS_NAME == "Darwin":
        raw_paths = [
            "/System/Library",
            "/System/Volumes",
            "/Volumes",
            "/dev",
            "/cores",
            "/private/var",
            os.path.join(HOME_DIR, "Library"),
        ]
    else:
        raw_paths = ["/proc", "/sys", "/dev", "/run", "/snap", "/var/lib", "/var/cache"]

    return frozenset(os.path.normcase(p) for p in raw_paths)


IGNORED_PATHS = get_ignored_paths()


def get_cache_dir() -> Path:
    if OS_NAME == "Windows":
        base = Path(os.environ.get("LOCALAPPDATA", HOME_DIR))
    elif OS_NAME == "Darwin":
        base = Path(HOME_DIR) / "Library" / "Caches"
    else:
        base = Path(os.environ.get("XDG_CACHE_HOME", Path(HOME_DIR) / ".cache"))

    cache_path = base / "pyspotlight"
    cache_path.mkdir(parents=True, exist_ok=True)
    return cache_path


def get_default_roots() -> list[str]:
    roots = [HOME_DIR]
    if OS_NAME == "Windows":
        for letter in string.ascii_uppercase:
            drive = f"{letter}:\\"
            if os.path.exists(drive):
                roots.append(drive)
    else:
        roots.append("/")
    return roots


def run_detached(command: list[str]) -> None:
    kwargs: dict = {
        "stdout": subprocess.DEVNULL,
        "stderr": subprocess.DEVNULL,
    }
    if OS_NAME != "Windows":
        kwargs["start_new_session"] = True
    subprocess.Popen(command, **kwargs)


def open_item(path: str) -> None:
    if OS_NAME == "Windows":
        os.startfile(path)
    elif OS_NAME == "Darwin":
        run_detached(["open", path])
    else:
        run_detached(["xdg-open", path])


def reveal_in_file_manager(path: str) -> None:
    if OS_NAME == "Windows":
        normalized = os.path.normpath(path)
        run_detached(["explorer", f"/select,{normalized}"])
    elif OS_NAME == "Darwin":
        run_detached(["open", "-R", path])
    else:
        run_detached(["xdg-open", os.path.dirname(path)])


def shorten_home_path(path: str) -> str:
    if path == HOME_DIR:
        return "~"
    if path.startswith(HOME_DIR + PATH_SEP):
        return "~" + path[len(HOME_DIR):]
    return path


def get_item_kind_label(path: str, is_dir: bool) -> str:
    if path.lower().endswith(".app"):
        return "Application"
    if is_dir:
        return "Folder"

    ext = os.path.splitext(path)[1]
    return ext[1:].upper() if ext else "File"


def should_recurse(
    entry: os.DirEntry,
    name: str,
    full_path: str,
    root_keys: frozenset[str],
) -> bool:
    if name.lower() in IGNORED_DIR_NAMES:
        return False

    norm_path = os.path.normcase(full_path)
    if norm_path in root_keys or norm_path in IGNORED_PATHS:
        return False

    if OS_NAME == "Windows":
        try:
            attrs = entry.stat(follow_symlinks=False).st_file_attributes
            return not bool(attrs & 0x400)
        except OSError:
            return False

    return True


def crawl_filesystem(roots: list[str], live_entries: list[FileEntry] | None = None) -> list[FileEntry]:
    normalized_roots = [os.path.normpath(r) for r in roots]
    root_keys = frozenset(os.path.normcase(r) for r in normalized_roots)
    entries = live_entries if live_entries is not None else []
    dir_queue: queue.Queue[str | None] = queue.Queue()

    for root in normalized_roots:
        dir_queue.put(root)

    def worker() -> None:
        while True:
            directory = dir_queue.get()
            try:
                if directory is None:
                    return
                try:
                    with os.scandir(directory) as scanner:
                        for item in scanner:
                            name = item.name
                            if name.startswith("."):
                                continue
                            try:
                                name.encode("utf-8")
                                is_dir = item.is_dir(follow_symlinks=False)
                            except (OSError, UnicodeEncodeError):
                                continue

                            full_path = item.path
                            entries.append((full_path, full_path.lower(), is_dir))
                            if is_dir and should_recurse(item, name, full_path, root_keys):
                                dir_queue.put(full_path)
                except OSError:
                    continue
            finally:
                dir_queue.task_done()

    workers = [threading.Thread(target=worker, daemon=True) for _ in range(CRAWLER_THREADS)]
    for w in workers:
        w.start()

    dir_queue.join()
    for _ in workers:
        dir_queue.put(None)

    return entries


def load_index_from_disk(db_path: Path) -> list[FileEntry]:
    create_sql = "CREATE TABLE IF NOT EXISTS files (path TEXT NOT NULL, is_dir INTEGER NOT NULL)"
    try:
        with closing(sqlite3.connect(db_path)) as conn:
            conn.execute(create_sql)
            cursor = conn.execute("SELECT path, is_dir FROM files")
            return [(path, path.lower(), bool(is_dir)) for path, is_dir in cursor]
    except sqlite3.Error:
        db_path.unlink(missing_ok=True)
        return []


def save_index_to_disk(db_path: Path, entries: list[FileEntry]) -> None:
    create_sql = "CREATE TABLE IF NOT EXISTS files (path TEXT NOT NULL, is_dir INTEGER NOT NULL)"
    try:
        with closing(sqlite3.connect(db_path)) as conn:
            conn.execute("PRAGMA synchronous = OFF")
            conn.execute(create_sql)
            with conn:
                conn.execute("DELETE FROM files")
                rows = ((path, int(is_dir)) for path, _, is_dir in entries)
                conn.executemany("INSERT INTO files (path, is_dir) VALUES (?, ?)", rows)
    except sqlite3.Error:
        pass


def parse_search_query(raw_text: str) -> dict:
    tokens: list[str] = []
    ext_filter: str | None = None
    dir_filter: bool | None = None

    for word in raw_text.lower().split():
        if word.startswith("ext:") and len(word) > 4:
            ext_filter = "." + word[4:].lstrip(".")
        elif word in ("kind:folder", "kind:dir"):
            dir_filter = True
        elif word == "kind:file":
            dir_filter = False
        else:
            tokens.append(word)

    longest_first = tuple(sorted(tokens, key=len, reverse=True))
    return {
        "tokens": longest_first,
        "raw_phrase": " ".join(tokens),
        "extension_filter": ext_filter,
        "dir_filter": dir_filter,
        "has_criteria": bool(longest_first) or ext_filter is not None or dir_filter is not None,
    }


def score_entry(entry: FileEntry, query: dict) -> float:
    _, lowered_path, is_dir = entry
    filename = lowered_path[lowered_path.rfind(PATH_SEP) + 1:]
    score = 0.0

    for token in query["tokens"]:
        idx = filename.find(token)
        if idx == 0:
            score += 100
        elif idx > 0:
            is_word_start = filename[idx - 1] in WORD_BOUNDARIES
            score += 70 if is_word_start else 50
        else:
            score += 10

    stem = filename.rsplit(".", 1)[0]
    raw_phrase = query["raw_phrase"]
    if raw_phrase and raw_phrase in (filename, stem):
        score += 200

    if filename.endswith(APP_EXTENSIONS):
        score += 40
    if is_dir:
        score += 5

    score -= len(filename) * 0.2
    score -= lowered_path.count(PATH_SEP) * 0.8
    return score


def compile_fuzzy_regex(chars: str) -> re.Pattern:
    non_sep = f"[^{re.escape(PATH_SEP)}]*"
    pattern_str = non_sep.join(re.escape(ch) for ch in chars)
    return re.compile(pattern_str)


def filter_entries(
    entries: list[FileEntry],
    query: dict,
    is_cancelled: Callable[[], bool],
    fuzzy_regex: re.Pattern | None,
) -> list[FileEntry] | None:
    collected: list[FileEntry] = []
    total = len(entries)

    for offset in range(0, total, SEARCH_CHUNK_SIZE):
        if is_cancelled():
            return None

        chunk = entries[offset : offset + SEARCH_CHUNK_SIZE]

        if fuzzy_regex is not None:
            search_fn = fuzzy_regex.search
            chunk = [e for e in chunk if search_fn(e[1])]
        else:
            for token in query["tokens"]:
                chunk = [e for e in chunk if token in e[1]]

        ext = query["extension_filter"]
        if ext:
            chunk = [e for e in chunk if e[1].endswith(ext)]

        want_dir = query["dir_filter"]
        if want_dir is not None:
            chunk = [e for e in chunk if e[2] == want_dir]

        collected.extend(chunk)
        if len(collected) >= CANDIDATE_CAP:
            break

    return collected


class SearchIndex:
    __slots__ = ("entries", "grams", "extensions", "chars", "short", "last")

    def __init__(self, entries: list[FileEntry]) -> None:
        grams: dict[str, array] = {}
        extensions: dict[str, array] = {}
        for idx, (_, lowered, _is_dir) in enumerate(entries):
            name = lowered[lowered.rfind(PATH_SEP) + 1:]
            seen: set[str] = set()
            for i in range(len(name) - GRAM_SIZE + 1):
                gram = name[i:i + GRAM_SIZE]
                if gram in seen:
                    continue
                seen.add(gram)
                bucket = grams.get(gram)
                if bucket is None:
                    grams[gram] = array("I", (idx,))
                else:
                    bucket.append(idx)
            dot = name.rfind(".")
            if dot >= 0:
                bucket = extensions.get(name[dot:])
                if bucket is None:
                    extensions[name[dot:]] = array("I", (idx,))
                else:
                    bucket.append(idx)
        self.entries = entries
        self.grams = grams
        self.extensions = extensions
        self.chars: dict[str, int] | None = None
        self.short: dict[str, list[int]] | None = None
        self.last: tuple[str, tuple[str, ...], list[int]] | None = None

    def build_extras(self) -> None:
        size_bytes = (len(self.entries) + 7) // 8
        char_bits: dict[str, bytearray] = {}
        heaps: dict[str, list[tuple[float, int]]] = {}
        for idx, (_, lowered, is_dir) in enumerate(self.entries):
            name = lowered[lowered.rfind(PATH_SEP) + 1:]

            byte_pos, bit = idx >> 3, 1 << (idx & 7)
            for ch in FUZZY_CHARS.intersection(name):
                bits = char_bits.get(ch)
                if bits is None:
                    bits = char_bits[ch] = bytearray(size_bytes)
                bits[byte_pos] |= bit

            static = -0.2 * len(name) - 0.8 * lowered.count(PATH_SEP)
            if name.endswith(APP_EXTENSIONS):
                static += 40
            if is_dir:
                static += 5
            stem = name.rsplit(".", 1)[0]
            done: set[str] = set()
            for word in _WORD_SPLIT.split(name):
                for size in (1, 2):
                    if len(word) < size:
                        break
                    gram = word[:size]
                    if gram in done:
                        continue
                    done.add(gram)
                    pos = name.find(gram)
                    score = static + (100 if pos == 0 else 70 if name[pos - 1] in WORD_BOUNDARIES else 50)
                    if gram == name or gram == stem:
                        score += 200
                    heap = heaps.get(gram)
                    if heap is None:
                        heaps[gram] = [(score, idx)]
                    elif len(heap) < SHORT_HEAP_SIZE:
                        heapq.heappush(heap, (score, idx))
                    elif score > heap[0][0]:
                        heapq.heapreplace(heap, (score, idx))

        short: dict[str, list[int]] = {}
        for gram, heap in heaps.items():
            ids: list[int] = []
            seen_ids: set[int] = set()
            for _, idx in sorted(heap, reverse=True):
                if idx not in seen_ids:
                    seen_ids.add(idx)
                    ids.append(idx)
            short[gram] = ids[:SHORT_TOP_K]
        self.chars = {ch: int.from_bytes(bits, "little") for ch, bits in char_bits.items()}
        self.short = short

    def quick_hits(self, query: dict) -> list[SearchHit] | None:
        short = self.short
        tokens = query["tokens"]
        if short is None or len(tokens) != 1 or query["extension_filter"] or query["dir_filter"] is not None:
            return None
        ids = short.get(tokens[0])
        if ids is None or len(ids) < SHORT_TOP_K:
            return None  
        entries = self.entries
        return [(entries[i][0], entries[i][2]) for i in ids]

    def reusable_matches(self, query_text: str, query: dict) -> list[int] | None:
        last = self.last
        if last is None:
            return None
        old_text, old_tokens, old_ids = last
        if not " ".join(query_text.lower().split()).startswith(old_text):
            return None
        new_tokens = query["tokens"]
        if all(any(old in new for new in new_tokens) for old in old_tokens):
            return old_ids
        return None

    def remember(self, query_text: str, query: dict, ids: list[int]) -> None:
        if (
            query["tokens"]
            and not query["extension_filter"]
            and query["dir_filter"] is None
            and len(ids) < CANDIDATE_CAP
        ):
            self.last = (" ".join(query_text.lower().split()), query["tokens"], ids)

    def _collect(self, candidates, query: dict, is_cancelled: Callable[[], bool], regex=None) -> list[int]:
        tokens = query["tokens"]
        ext = query["extension_filter"]
        want_dir = query["dir_filter"]
        entries = self.entries
        found: list[int] = []
        for n, idx in enumerate(candidates):
            if n % 4096 == 0 and is_cancelled():
                return []
            entry = entries[idx]
            lowered = entry[1]
            name = lowered[lowered.rfind(PATH_SEP) + 1:]
            if regex is not None:
                if not regex.search(name):
                    continue
            elif any(token not in name for token in tokens):
                continue
            if ext and not name.endswith(ext):
                continue
            if want_dir is not None and entry[2] != want_dir:
                continue
            found.append(idx)
            if len(found) >= CANDIDATE_CAP:
                break
        return found

    def lookup(
        self, query: dict, is_cancelled: Callable[[], bool], previous: list[int] | None = None
    ) -> list[int] | None:
        tokens = query["tokens"]
        candidates = previous
        for token in tokens:
            for i in range(len(token) - GRAM_SIZE + 1):
                bucket = self.grams.get(token[i:i + GRAM_SIZE])
                if bucket is None:
                    return []
                if candidates is None or len(bucket) < len(candidates):
                    candidates = bucket
        if candidates is None:
            ext = query["extension_filter"]
            if ext and not tokens:
                candidates = self.extensions.get(ext, ())
            else:
                return None
        return self._collect(candidates, query, is_cancelled)

    def _ids_in(self, bitset: int):
        data = bitset.to_bytes((len(self.entries) + 7) // 8, "little")
        for match in _NONZERO_BYTE.finditer(data):
            base = match.start() << 3
            value = data[match.start()]
            while value:
                low = value & -value
                yield base + low.bit_length() - 1
                value ^= low

    def fuzzy(self, chars: str, query: dict, is_cancelled: Callable[[], bool]) -> list[int] | None:
        if self.chars is None:
            return None
        letters = {c for c in chars if c in FUZZY_CHARS}
        if not letters:
            return None
        combined = -1
        for letter in letters:
            bitset = self.chars.get(letter)
            if not bitset:
                return []
            combined &= bitset
        if not combined:
            return []
        return self._collect(self._ids_in(combined), query, is_cancelled, regex=compile_fuzzy_regex(chars))


def search_entries(
    entries: list[FileEntry],
    query_text: str,
    is_cancelled: Callable[[], bool],
    index: SearchIndex | None = None,
) -> list[SearchHit]:
    query = parse_search_query(query_text)
    if not query["has_criteria"]:
        return []

    if index is not None:
        quick = index.quick_hits(query)
        if quick is not None:
            return quick

    matches: list[FileEntry] | None = None
    if index is not None:
        ids = index.lookup(query, is_cancelled, index.reusable_matches(query_text, query))
        if is_cancelled():
            return []
        if ids is not None:
            index.remember(query_text, query, ids)
            matches = [index.entries[i] for i in ids]
    if matches is None:
        matches = filter_entries(entries, query, is_cancelled, fuzzy_regex=None)
        if matches is None:
            return []

    joined_tokens = "".join(query["tokens"])
    if FUZZY_FALLBACK and not matches and len(joined_tokens) >= MIN_FUZZY_CHARS:
        fuzzy_ids = index.fuzzy(joined_tokens, query, is_cancelled) if index is not None else None
        if fuzzy_ids is not None:
            matches = [index.entries[i] for i in fuzzy_ids]
        else:
            fuzzy_regex = compile_fuzzy_regex(joined_tokens)
            matches = filter_entries(entries, query, is_cancelled, fuzzy_regex=fuzzy_regex)
        if matches is None or is_cancelled():
            return []

    top_entries = heapq.nlargest(MAX_RESULTS, matches, key=lambda item: score_entry(item, query))
    return [(path, is_dir) for path, _, is_dir in top_entries]


class Row(NamedTuple):
    action: str  
    target: str
    title: str
    detail: str
    kind: str


class Card(NamedTuple):
    text: str
    hint: str
    copy: str
    big: bool = False


def _safe_pow(base: float, exponent: float) -> float:
    if abs(exponent) > MAX_EXPONENT:
        raise ValueError("exponent too large")
    return base**exponent


def _safe_factorial(n: float) -> int:
    if n != int(n) or n < 0 or n > MAX_FACTORIAL:
        raise ValueError("bad factorial argument")
    return math.factorial(int(n))


_BIN_OPS: dict[type, Callable] = {
    ast.Add: operator.add,
    ast.Sub: operator.sub,
    ast.Mult: operator.mul,
    ast.Div: operator.truediv,
    ast.FloorDiv: operator.floordiv,
    ast.Mod: operator.mod,
    ast.Pow: _safe_pow,
}
_UNARY_OPS: dict[type, Callable] = {ast.UAdd: operator.pos, ast.USub: operator.neg}
CALC_FUNCS: dict[str, Callable] = {
    "sqrt": math.sqrt, "sin": math.sin, "cos": math.cos, "tan": math.tan,
    "asin": math.asin, "acos": math.acos, "atan": math.atan,
    "log": math.log, "ln": math.log, "log10": math.log10, "log2": math.log2,
    "exp": math.exp, "floor": math.floor, "ceil": math.ceil,
    "abs": abs, "round": round, "radians": math.radians, "degrees": math.degrees,
    "factorial": _safe_factorial,
}
CALC_CONSTS = {"pi": math.pi, "e": math.e, "tau": math.tau}

_MATH_PREFIX = re.compile(r"^(?:what\s+is|what's|whats|calculate|calc|compute|evaluate|solve)\s+")
_PERCENT_OF = re.compile(r"(\d+(?:\.\d+)?)\s*%\s*of\s*(\d+(?:\.\d+)?)")
_MATH_CHARS = re.compile(r"[0-9a-z\s+\-*/%().,]+")
_EQ_CHARS = re.compile(r"[0-9a-z\s+\-*/^().=]+")
_EQ_WORDS = frozenset({"sqrt", "sin", "cos", "tan", "log", "ln", "exp", "pi", "abs"})


def normalize_math(text: str) -> str:
    expr = _MATH_PREFIX.sub("", text.lower().strip())
    expr = expr.rstrip("=? ").strip()
    expr = _PERCENT_OF.sub(r"(\1/100*\2)", expr)
    return expr.replace("^", "**").replace("\u00d7", "*").replace("\u00f7", "/")


def _eval_node(node: ast.AST):
    if isinstance(node, ast.Expression):
        return _eval_node(node.body)
    if isinstance(node, ast.Constant):
        if type(node.value) in (int, float):
            return node.value
        raise ValueError("unsupported literal")
    if isinstance(node, ast.Name):
        if node.id in CALC_CONSTS:
            return CALC_CONSTS[node.id]
        raise ValueError("unknown name")
    if isinstance(node, ast.BinOp):
        op = _BIN_OPS.get(type(node.op))
        if op is None:
            raise ValueError("unsupported operator")
        return op(_eval_node(node.left), _eval_node(node.right))
    if isinstance(node, ast.UnaryOp):
        op = _UNARY_OPS.get(type(node.op))
        if op is None:
            raise ValueError("unsupported operator")
        return op(_eval_node(node.operand))
    if isinstance(node, ast.Call):
        if isinstance(node.func, ast.Name) and node.func.id in CALC_FUNCS and not node.keywords:
            return CALC_FUNCS[node.func.id](*(_eval_node(arg) for arg in node.args))
    raise ValueError("unsupported expression")


def format_number(value) -> str:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValueError("not a real number")
    if isinstance(value, float):
        if not math.isfinite(value):
            raise ValueError("not finite")
        if value.is_integer() and abs(value) < 1e15:
            return str(int(value))
        return f"{value:.12g}"
    digits = len(str(abs(value)))
    return str(value) if digits <= 30 else f"{float(value):.10g}"


def calculate(text: str) -> Card | None:
    expr = normalize_math(text)
    if not expr or len(expr) > MAX_MATH_CHARS or not _MATH_CHARS.fullmatch(expr):
        return None
    try:
        tree = ast.parse(expr, mode="eval")
        if not any(isinstance(node, (ast.BinOp, ast.Call)) for node in ast.walk(tree)):
            return None
        result = format_number(_eval_node(tree))
    except (SyntaxError, ValueError, ArithmeticError, TypeError, RecursionError, MemoryError):
        return None
    return Card(f"= {result}", f"{text.strip()}  \u00b7  click to copy", result, big=True)


def split_equation(text: str) -> tuple[str, str] | None:
    """Return (left, right) if the text looks like an equation in one variable."""
    expr = _MATH_PREFIX.sub("", text.lower().strip())
    if len(expr) > MAX_MATH_CHARS or expr.count("=") != 1 or not _EQ_CHARS.fullmatch(expr):
        return None
    left, right = (side.strip() for side in expr.split("="))
    if not left or not right:
        return None
    words = re.findall(r"[a-z]+", expr)
    if any(len(w) > 1 and w not in _EQ_WORDS for w in words):
        return None
    if not any(len(w) == 1 for w in words):
        return None
    return left, right


def looks_like_equation(text: str) -> bool:
    return split_equation(text) is not None


def _format_solution(value) -> str:
    try:
        approx = f"{float(value):.6g}"
    except (TypeError, ValueError):
        return re.sub(r"\bI\b", "i", str(value)).replace("**", "^")
    if getattr(value, "is_Float", False):
        return approx
    exact = str(value).replace("**", "^")
    return exact if approx == exact else f"{exact} \u2248 {approx}"


def solve_equation(text: str) -> Card | None:
    sides = split_equation(text)
    if sides is None:
        return None
    try:
        import sympy
        from sympy.parsing.sympy_parser import (
            convert_xor,
            implicit_multiplication_application,
            parse_expr,
            standard_transformations,
        )
    except ImportError:
        return Card("Solving equations needs sympy", "Install it with: pip install sympy", "")

    transforms = standard_transformations + (implicit_multiplication_application, convert_xor)
    try:
        equation = sympy.Eq(*(parse_expr(side, transformations=transforms) for side in sides))
        variables = sorted(equation.free_symbols, key=str)
        if len(variables) != 1:
            return None
        solutions = sympy.solve(equation, variables[0])
    except Exception:
        return None

    if not solutions:
        return Card("No solution", f"{text.strip()}  \u00b7  click to copy", "No solution")
    answer = ",  ".join(f"{variables[0]} = {_format_solution(s)}" for s in solutions)
    return Card(answer, f"{text.strip()}  \u00b7  click to copy", answer, big=True)

QUESTION_WORDS = frozenset({
    "who", "whom", "whose", "what", "whats", "what's", "when", "where", "why", "how", "which",
    "is", "are", "was", "were", "do", "does", "did", "can", "could", "should", "would", "will",
})
_STOP_WORDS = frozenset({
    "the", "and", "for", "with", "that", "this", "from", "about", "who", "what", "when", "where",
    "why", "how", "which", "are", "was", "were", "does", "did", "has", "have", "can", "will",
})
_LEADING_QUESTION = re.compile(r"^(?:who|what|when|where|why|how|which)(?:'s|\s+(?:is|are|was|were|did|does|do))?\s+")


def is_question(text: str) -> bool:
    lowered = text.strip().lower()
    words = lowered.split()
    if not words or "ext:" in lowered or "kind:" in lowered:
        return False
    if lowered.endswith("?"):
        return True
    return len(words) >= 3 and words[0] in QUESTION_WORDS


def google_search_url(query: str) -> str:
    return "https://www.google.com/search?q=" + urllib.parse.quote_plus(query)


class WebError(Exception):
    """The web service could not be reached. The message is shown to the user."""

def describe_web_error(err: Exception) -> str:
    reason = getattr(err, "reason", err)
    if isinstance(reason, ssl.SSLCertVerificationError):
        return 'SSL certificate check failed. On a Mac, run "Install Certificates.command" in your Python folder.'
    if isinstance(reason, (socket.timeout, TimeoutError)):
        return "The request timed out."
    return "Check your internet connection."


def http_get_json(url: str) -> dict | None:
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT, "Accept": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=WEB_TIMEOUT_S) as response:
            data = json.loads(response.read().decode("utf-8", "replace"))
    except urllib.error.HTTPError:
        return None 
    except (OSError, http.client.HTTPException) as err:
        raise WebError(describe_web_error(err)) from err
    except ValueError:
        return None
    return data if isinstance(data, dict) else None


def trim_answer(text: str) -> str:
    text = " ".join(text.split())
    if len(text) <= ANSWER_MAX_CHARS:
        return text
    cut = text[:ANSWER_MAX_CHARS]
    sentence_end = max(cut.rfind(". "), cut.rfind("! "), cut.rfind("? "))
    if sentence_end > ANSWER_MAX_CHARS // 2:
        return cut[: sentence_end + 1]
    return cut.rsplit(" ", 1)[0] + "\u2026"


def fetch_duckduckgo_answer(question: str) -> Card | None:
    params = urllib.parse.urlencode(
        {"q": question, "format": "json", "no_html": 1, "skip_disambig": 1, "t": "pyspotlight"}
    )
    data = http_get_json("https://api.duckduckgo.com/?" + params)
    if not data:
        return None
    for key in ("Answer", "AbstractText", "Definition"):
        value = data.get(key)
        if isinstance(value, str) and value.strip():
            source = data.get("AbstractSource") if key != "Answer" else None
            text = trim_answer(value)
            return Card(text, f"{source or 'DuckDuckGo'}  \u00b7  click to copy", text)
    return None


def fetch_wikipedia_answer(question: str) -> Card | None:
    topic = _LEADING_QUESTION.sub("", question.lower()) or question
    params = urllib.parse.urlencode(
        {"action": "query", "list": "search", "srsearch": topic, "srlimit": 1, "srprop": "", "format": "json"}
    )
    data = http_get_json("https://en.wikipedia.org/w/api.php?" + params)
    hits = ((data or {}).get("query") or {}).get("search") or []
    if not hits:
        return None
    title = hits[0].get("title")
    if not title:
        return None
    terms = [w for w in re.findall(r"\w+", topic.lower()) if len(w) >= 3 and w not in _STOP_WORDS]
    if terms and not any(term in title.lower() for term in terms):
        return None 
    summary = http_get_json(
        "https://en.wikipedia.org/api/rest_v1/page/summary/" + urllib.parse.quote(title.replace(" ", "_"), safe="")
    )
    if not summary or summary.get("type") == "disambiguation":
        return None
    extract = summary.get("extract")
    if not isinstance(extract, str) or not extract.strip():
        return None
    text = trim_answer(extract)
    return Card(text, f"Wikipedia: {title}  \u00b7  click to copy", text)


def fetch_web_answer(question: str) -> Card | None:
    cleaned = question.strip().rstrip("?").strip()
    try:
        return fetch_duckduckgo_answer(cleaned) or fetch_wikipedia_answer(cleaned)
    except WebError as err:
        return Card("Couldn't reach the web", str(err), "")


def run_app(roots: list[str], use_window_frame: bool) -> None:
    db_path = get_cache_dir() / "index.db"
    state = {
        "entries": [],
        "is_indexing": False,
        "results": [],
        "generation": 0,
        "debounce_id": None,
        "is_expanded": False,
        "summary": "",
        "last_status": "",
        "query": "",
        "mode": None,
        "card": None,
        "file_hits": [],
        "slow_id": None,
        "index": None,
    }
    inbox: queue.Queue = queue.Queue()
    shortcut_mod = "Command" if OS_NAME == "Darwin" else "Control"

    root = tk.Tk()
    root.title("Spotlight")
    root.configure(
        bg="#1c1c1e",
        highlightthickness=1,
        highlightbackground="#38383a",
    )
    root.attributes("-topmost", True)

    if not use_window_frame and OS_NAME != "Darwin":
        root.overrideredirect(True)

    dpi_scale = root.winfo_fpixels("1i") / 96.0
    window_width = int(WINDOW_WIDTH * dpi_scale)

    default_family = tkfont.nametofont("TkDefaultFont").actual("family")
    font_query = tkfont.Font(family=default_family, size=22)
    font_row = tkfont.Font(family=default_family, size=13)
    font_status = tkfont.Font(family=default_family, size=10)
    font_card = tkfont.Font(family=default_family, size=24, weight="bold")
    row_height = font_row.metrics("linespace") + int(14 * dpi_scale)

    style = ttk.Style(root)
    style.theme_use("clam")
    style.configure(
        "Spotlight.Treeview",
        background="#242426",
        fieldbackground="#242426",
        foreground="#f2f2f7",
        borderwidth=0,
        relief="flat",
        rowheight=row_height,
        font=font_row,
    )
    style.map(
        "Spotlight.Treeview",
        background=[("selected", "#3a3a3c")],
        foreground=[("selected", "#ffffff")],
    )
    style.layout("Spotlight.Treeview", [("Treeview.treearea", {"sticky": "nswe"})])

    query_var = tk.StringVar()
    header_frame = tk.Frame(root, bg="#1c1c1e", padx=22, pady=16)
    search_entry = tk.Entry(
        header_frame,
        textvariable=query_var,
        font=font_query,
        bg="#1c1c1e",
        fg="#f2f2f7",
        insertbackground="#f2f2f7",
        relief="flat",
        borderwidth=0,
        highlightthickness=0,
    )
    search_entry.pack(fill="x")
    header_frame.pack(fill="x")

    divider = tk.Frame(root, height=1, bg="#38383a")
    results_frame = tk.Frame(root, bg="#242426")

    status_label = tk.Label(
        results_frame,
        anchor="w",
        padx=16,
        pady=6,
        bg="#242426",
        fg="#8e8e93",
        font=font_status,
    )
    card_wrap = window_width - int(44 * dpi_scale)
    answer_card = tk.Frame(results_frame, bg="#242426", padx=22, pady=12, cursor="hand2")
    answer_label = tk.Label(
        answer_card, anchor="w", justify="left", wraplength=card_wrap,
        bg="#242426", fg="#f2f2f7", font=font_row, cursor="hand2",
    )
    answer_hint = tk.Label(
        answer_card, anchor="w", justify="left", wraplength=card_wrap,
        bg="#242426", fg="#8e8e93", font=font_status, cursor="hand2",
    )
    answer_label.pack(fill="x")
    answer_hint.pack(fill="x", pady=(4, 0))

    results_tree = ttk.Treeview(
        results_frame,
        style="Spotlight.Treeview",
        columns=("path", "kind"),
        show="tree",
        selectmode="browse",
    )
    results_tree.column("#0", width=int(300 * dpi_scale), stretch=True)
    results_tree.column("path", width=int(340 * dpi_scale), stretch=True)
    results_tree.column("kind", width=int(90 * dpi_scale), stretch=False, anchor="e")

    def fit_window_height() -> None:
        root.update_idletasks()
        total_height = header_frame.winfo_reqheight()
        if state["is_expanded"]:
            visible_count = min(len(state["results"]), VISIBLE_ROWS)
            total_height += 1 + (visible_count * row_height) + status_label.winfo_reqheight()
            if state["card"] is not None:
                total_height += answer_card.winfo_reqheight()
        root.geometry(f"{window_width}x{total_height}")

    def toggle_drawer(open_drawer: bool) -> None:
        if open_drawer == state["is_expanded"]:
            return
        state["is_expanded"] = open_drawer
        if open_drawer:
            divider.pack(fill="x")
            results_frame.pack(fill="both", expand=True)
        else:
            divider.pack_forget()
            results_frame.pack_forget()

    def update_status_bar(force: bool = False) -> None:
        if not state["is_expanded"]:
            return
        segments = [state["summary"], f"{len(state['entries']):,} items indexed"]
        if state["is_indexing"]:
            segments.append("updating index")

        status_text = "  \u00b7  ".join(s for s in segments if s)
        if force or status_text != state["last_status"]:
            state["last_status"] = status_text
            status_label.configure(text=status_text)

    def collapse_results() -> None:
        state["results"] = []
        state["file_hits"] = []
        state["card"] = None
        state["mode"] = None
        state["query"] = ""
        results_tree.delete(*results_tree.get_children())
        toggle_drawer(False)
        fit_window_height()

    def layout_drawer() -> None:
        for widget in (status_label, answer_card, results_tree):
            widget.pack_forget()
        status_label.pack(side="bottom", fill="x")
        if state["card"] is not None:
            answer_card.pack(side="top", fill="x")
        if state["results"]:
            results_tree.pack(fill="both", expand=True)

    def build_rows() -> list[Row]:
        rows = []
        for path, is_dir in state["file_hits"]:
            parent_dir, filename = os.path.split(path)
            rows.append(Row(
                "open", path, filename or path,
                shorten_home_path(parent_dir), get_item_kind_label(path, is_dir),
            ))
        query = state["query"]
        mode = state["mode"]
        wants_google = mode == "question" or (not rows and mode not in ("math", "equation"))
        if query and wants_google:
            shown = query if len(query) <= 44 else query[:43].rstrip() + "\u2026"
            rows.append(Row("url", google_search_url(query), "Search Google", f'"{shown}"', "Web"))
        return rows

    def refresh_view(elapsed_ms: float | None = None, keep_selection: bool = False) -> None:
        selected = results_tree.selection()
        previous_idx = int(selected[0]) if selected else 0
        rows = build_rows()
        state["results"] = rows
        results_tree.delete(*results_tree.get_children())

        for idx, row in enumerate(rows):
            results_tree.insert("", "end", iid=str(idx), text=row.title, values=(row.detail, row.kind))

        if rows:
            results_tree.configure(height=min(len(rows), VISIBLE_ROWS))
            target = str(min(previous_idx, len(rows) - 1)) if keep_selection else "0"
            results_tree.selection_set(target)
            results_tree.see(target)

        if elapsed_ms is not None:
            count = len(state["file_hits"])
            if count:
                label = "result" if count == 1 else "results"
                state["summary"] = f"{count} {label} in {elapsed_ms:.0f} ms"
            else:
                state["summary"] = "" if state["mode"] in ("math", "equation") else "No files found"

        card = state["card"]
        if card is not None:
            answer_label.configure(text=card.text, font=font_card if card.big else font_row)
            answer_hint.configure(text=card.hint)

        toggle_drawer(bool(rows) or card is not None)
        layout_drawer()
        update_status_bar(force=True)
        fit_window_height()

    def get_selected_row() -> Row | None:
        selected = results_tree.selection()
        if not selected:
            return None
        return state["results"][int(selected[0])]

    def move_selection(step: int) -> str:
        children = results_tree.get_children()
        if children:
            selected = results_tree.selection()
            current_idx = int(selected[0]) if selected else -1
            next_idx = max(0, min(len(children) - 1, current_idx + step))
            target_iid = str(next_idx)
            results_tree.selection_set(target_iid)
            results_tree.see(target_iid)
        return "break"

    def copy_text(value: str) -> None:
        root.clipboard_clear()
        root.clipboard_append(value)
        root.update()
        status_label.configure(text="Copied to clipboard")

    def copy_card(_: tk.Event | None = None) -> None:
        card = state["card"]
        if card is not None and card.copy:
            copy_text(card.copy)

    def open_selected(_: tk.Event | None = None, reveal: bool = False) -> str:
        row = get_selected_row()
        if row is None:
            copy_card()
            return "break"
        try:
            if row.action == "url":
                if not webbrowser.open(row.target):
                    raise OSError("no web browser available")
            elif reveal:
                reveal_in_file_manager(row.target)
            else:
                open_item(row.target)
        except OSError as err:
            status_label.configure(text=f"Could not open: {err}")
        else:
            root.destroy()
        return "break"

    def copy_selected_path() -> None:
        row = get_selected_row()
        if row is None:
            copy_card()
        else:
            copy_text(row.target)

    for card_widget in (answer_card, answer_label, answer_hint):
        card_widget.bind("<Button-1>", lambda _: (copy_card(), root.after_idle(search_entry.focus_set)))

    context_menu = tk.Menu(
        root,
        tearoff=False,
        bg="#242426",
        fg="#f2f2f7",
        activebackground="#3a3a3c",
        activeforeground="#ffffff",
    )
    context_menu.add_command(label="Open", command=open_selected)
    context_menu.add_command(label="Show in folder", command=lambda: open_selected(reveal=True))
    context_menu.add_command(label="Copy path", command=copy_selected_path)

    def open_context_menu(event: tk.Event) -> None:
        row_iid = results_tree.identify_row(event.y)
        if row_iid:
            results_tree.selection_set(row_iid)
            context_menu.tk_popup(event.x_root, event.y_root)

    def start_indexing_thread(load_cache_first: bool) -> None:
        if state["is_indexing"]:
            return

        def job() -> None:
            state["is_indexing"] = True
            try:
                if load_cache_first:
                    state["entries"] = load_index_from_disk(db_path)
                    inbox.put(("index_updated", None))
                    if state["entries"]:
                        cached_index = SearchIndex(state["entries"])
                        state["index"] = cached_index
                        cached_index.build_extras()

                live_list = state["entries"] if not state["entries"] else None
                crawled = crawl_filesystem(roots, live_entries=live_list)
                state["entries"] = crawled
                fresh_index = SearchIndex(crawled)
                state["index"] = fresh_index
                inbox.put(("index_updated", None))
                fresh_index.build_extras()
                save_index_to_disk(db_path, crawled)
            finally:
                state["is_indexing"] = False

        threading.Thread(target=job, daemon=True).start()

    def run_file_search(query_text: str, gen: int) -> None:
        def job() -> None:
            t0 = time.perf_counter()
            hits = search_entries(
                state["entries"],
                query_text,
                is_cancelled=lambda: gen != state["generation"],
                index=state["index"],
            )
            elapsed_ms = (time.perf_counter() - t0) * 1000
            inbox.put(("search_done", (gen, hits, elapsed_ms)))

        threading.Thread(target=job, daemon=True).start()

    def start_slow_lookup(gen: int, mode: str, text: str) -> None:
        state["slow_id"] = None
        if gen != state["generation"]:
            return

        def job() -> None:
            card = solve_equation(text) if mode == "equation" else fetch_web_answer(text)
            inbox.put(("card_done", (gen, card)))

        threading.Thread(target=job, daemon=True).start()

    def trigger_search() -> None:
        state["debounce_id"] = None
        state["generation"] += 1
        query_text = query_var.get().strip()

        if state["slow_id"] is not None:
            root.after_cancel(state["slow_id"])
            state["slow_id"] = None

        if not query_text:
            collapse_results()
            return

        gen = state["generation"]
        state["query"] = query_text

        math_card = calculate(query_text)
        if math_card is not None:
            state["mode"], state["card"] = "math", math_card
        elif looks_like_equation(query_text):
            state["mode"], state["card"] = "equation", Card("Solving\u2026", "Working it out", "")
        elif is_question(query_text):
            state["mode"], state["card"] = "question", Card("Looking that up\u2026", "Searching online", "")
        else:
            state["mode"], state["card"] = None, None

        if state["mode"] in ("equation", "question"):
            mode = state["mode"]
            state["slow_id"] = root.after(
                SLOW_LOOKUP_DELAY_MS, lambda: start_slow_lookup(gen, mode, query_text)
            )

        refresh_view(keep_selection=True)
        run_file_search(query_text, gen)

    def on_query_edited(*_: object) -> None:
        if state["debounce_id"] is not None:
            root.after_cancel(state["debounce_id"])
        state["debounce_id"] = root.after(DEBOUNCE_DELAY_MS, trigger_search)

    def poll_background_events() -> None:
        while True:
            try:
                event_type, payload = inbox.get_nowait()
            except queue.Empty:
                break

            if event_type == "search_done":
                generation, hits, elapsed_ms = payload
                if generation == state["generation"]:
                    state["file_hits"] = hits
                    refresh_view(elapsed_ms=elapsed_ms)
            elif event_type == "card_done":
                generation, card = payload
                if generation == state["generation"]:
                    state["card"] = card
                    if card is None and state["mode"] == "equation":
                        state["mode"] = None
                    elif card is None and state["mode"] == "question":
                        state["card"] = Card("No instant answer found", "Try the Google search below", "")
                    refresh_view(keep_selection=True)
            elif event_type == "index_updated" and query_var.get().strip():
                run_file_search(query_var.get().strip(), state["generation"])

        update_status_bar()
        root.after(UI_POLL_INTERVAL_MS, poll_background_events)

    def schedule_periodic_reindex() -> None:
        start_indexing_thread(load_cache_first=False)
        root.after(AUTO_REINDEX_MS, schedule_periodic_reindex)

    query_var.trace_add("write", on_query_edited)
    search_entry.bind("<Down>", lambda _: move_selection(1))
    search_entry.bind("<Up>", lambda _: move_selection(-1))
    search_entry.bind("<Next>", lambda _: move_selection(VISIBLE_ROWS))
    search_entry.bind("<Prior>", lambda _: move_selection(-VISIBLE_ROWS))
    search_entry.bind("<Return>", open_selected)
    search_entry.bind(f"<{shortcut_mod}-Return>", lambda _: open_selected(reveal=True))
    search_entry.bind(f"<{shortcut_mod}-Shift-C>", lambda _: copy_selected_path())
    search_entry.bind(f"<{shortcut_mod}-r>", lambda _: start_indexing_thread(load_cache_first=False))
    root.bind_all("<Escape>", lambda _: root.destroy())

    results_tree.bind("<Double-1>", open_selected)
    results_tree.bind("<Button-1>", lambda _: root.after_idle(search_entry.focus_set))
    for right_click in ("<Button-3>", "<Button-2>", "<Control-Button-1>"):
        results_tree.bind(right_click, open_context_menu)

    root.update_idletasks()
    initial_height = header_frame.winfo_reqheight()
    pos_x = (root.winfo_screenwidth() - window_width) // 2
    pos_y = int(root.winfo_screenheight() * 0.2)
    root.geometry(f"{window_width}x{initial_height}+{pos_x}+{pos_y}")

    def focus_search_box() -> None:
        root.focus_force()
        search_entry.focus_force()

    root.after(80, focus_search_box)

    start_indexing_thread(load_cache_first=True)
    root.after(UI_POLL_INTERVAL_MS, poll_background_events)
    root.after(AUTO_REINDEX_MS, schedule_periodic_reindex)
    root.mainloop()


roots = get_default_roots()
run_app(roots, use_window_frame=False)