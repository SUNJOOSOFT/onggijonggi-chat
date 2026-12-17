"""원본 docx의 서식을 유지한 채 지정한 문장만 바꾸고, 끝에 신구조문 대비표를 붙인다.

문단 스타일·번호·표·머리글은 건드리지 않고, 바꿀 문장이 걸친 run의 글자만 고친다(바꾼 글은 시작 run의 서식을 따른다).
바꿀 문장은 문서 전체에서 정확히 한 곳(한 문단 안)에 있어야 한다 — 없거나 여러 곳이면 엉뚱한 곳을 고치지 않게 실패한다.
한 문단 안에서 못 찾으면 여러 문단에 걸쳐 정확히 한 곳에 있는지 보고, 실제로 바뀌는 부분(before·after에서 앞뒤 같은 글을 뺀 것)이 한 문단 안이면 그 부분만 고친다(이슈 #438).
그때 문단 경계에 글을 끼워 넣는 수정은 before·after를 줄바꿈으로 문단마다 나눠 보냈을 때만 고치고, 나눔이 없으면 위치가 갈리지 않아 거절한다.
공백(줄바꿈·연속 공백)은 비교할 때만 하나로 본다. 검색 조각처럼 공백이 정리된 글을 그대로 넘겨도 찾게 하기 위해서다.
"""

from collections.abc import Iterator
from io import BytesIO

from docx import Document
from docx.document import Document as DocxDocument
from docx.table import Table
from docx.text.paragraph import Paragraph
from pydantic import BaseModel, ConfigDict, Field

from app.errors import WorkerError

MAX_EDITS = 50
MAX_EDIT_TEXT = 2_000
TABLE_TITLE = "신구조문 대비표"


class DocumentEdit(BaseModel):
    model_config = ConfigDict(extra="forbid")

    before: str = Field(min_length=1, max_length=MAX_EDIT_TEXT)
    after: str = Field(max_length=MAX_EDIT_TEXT)


def revise(content: bytes, edits: list[DocumentEdit]) -> bytes:
    if not 1 <= len(edits) <= MAX_EDITS:
        raise WorkerError(400, "VALIDATION_ERROR", f"edits must have 1 to {MAX_EDITS} items")
    try:
        document = Document(BytesIO(content))
    except Exception as error:  # python-docx는 깨진 zip·xml에 여러 예외를 낸다.
        raise WorkerError(422, "UNPROCESSABLE_DOCUMENT", "Source is not a valid docx document") from error

    paragraphs = list(_paragraphs(document))
    # 문단별 (현행, 개정). 한 문단을 여러 번 고치면 처음 글과 마지막 글을 남긴다.
    changes: dict[int, tuple[str, str]] = {}
    for number, edit in enumerate(edits, start=1):
        index, original = _replace_once(paragraphs, edit, number)
        changes[index] = (changes[index][0] if index in changes else original, _text(paragraphs[index]))

    _append_comparison_table(document, [changes[index] for index in sorted(changes)])
    output = BytesIO()
    document.save(output)
    return output.getvalue()


def _replace_once(paragraphs: list[Paragraph], edit: DocumentEdit, number: int) -> tuple[int, str]:
    """before가 정확히 한 곳에 있으면 바꾸고, 그 문단의 위치와 바꾸기 전 글을 돌려준다."""
    target, _ = _normalize(edit.before)
    found: list[tuple[int, int]] = []
    for index, paragraph in enumerate(paragraphs):
        normalized, _ = _normalize(_text(paragraph))
        start = normalized.find(target)
        while start != -1:
            found.append((index, start))
            start = normalized.find(target, start + 1)
    if not found:
        return _replace_across_paragraphs(paragraphs, edit, number)
    if len(found) > 1:
        raise WorkerError(422, "EDIT_AMBIGUOUS", f"edit {number}: before text appears {len(found)} times")

    index, start = found[0]
    paragraph = paragraphs[index]
    original = _text(paragraph)
    _, positions = _normalize(original)
    _replace_range(paragraph, positions[start], positions[start + len(target) - 1] + 1, edit.after)
    return index, original

def _replace_across_paragraphs(paragraphs: list[Paragraph], edit: DocumentEdit, number: int) -> tuple[int, str]:
    """before가 한 문단 안에 없을 때: 여러 문단에 걸쳐 정확히 한 곳에 있고, 실제로 바뀌는 부분이 한 문단 안이면 그 부분만 바꾼다.

    모델은 검색 조각을 옮기다가 조 제목이나 다음 문단까지 before에 넣는 일이 잦다. 그 글 전체는 앞뒤 맥락으로만 쓰고(어디인지 찾는 용도),
    before와 after의 앞쪽·뒤쪽 같은 부분을 빼고 남는 글을 바꾼다. 남는 글이 여러 문단에 걸치면 어느 글을 어떻게 나눌지 알 수 없어 거절한다.

    문단 경계에 글을 끼워 넣는 수정은 공백으로 이어 붙인 글만으로는 앞 문단 끝인지 다음 문단 앞인지 갈리지 않는다. before·after를
    줄바꿈으로 문단마다 나눠 보냈으면 그 나눔대로 문단끼리 비교하고, 나눔이 없으면 그런 수정은 거절한다(이슈 #438, #464 리뷰).
    """
    target, _ = _normalize(edit.before)
    new_text, _ = _normalize(edit.after)
    texts: list[tuple[int, str, list[int]]] = []  # (문단 번호, 공백을 줄인 글, 글자별 원래 위치)
    for index, paragraph in enumerate(paragraphs):
        normalized, positions = _normalize(_text(paragraph))
        if normalized:
            texts.append((index, normalized, positions))
    joined = " ".join(text for _, text, _ in texts)

    found: list[int] = []
    start = joined.find(target)
    while start != -1:
        found.append(start)
        start = joined.find(target, start + 1)
    if not found:
        raise WorkerError(422, "EDIT_NOT_FOUND", f"edit {number}: before text was not found in a single paragraph")
    if len(found) > 1:
        raise WorkerError(422, "EDIT_AMBIGUOUS", f"edit {number}: before text appears {len(found)} times")
    match_start, match_end = found[0], found[0] + len(target)

    # before가 걸친 문단마다 그 안에 든 조각: (합친 글에서 조각의 시작, 끝)
    pieces: list[tuple[int, int]] = []
    boundaries: list[int] = []  # 문단 사이 공백의 위치
    offset = 0
    for _, normalized, _ in texts:
        end = offset + len(normalized)
        if max(match_start, offset) < min(match_end, end):
            pieces.append((max(match_start, offset), min(match_end, end)))
        if offset > 0:
            boundaries.append(offset - 1)
        offset = end + 1

    before_parts = _lines(edit.before)
    after_parts = _lines(edit.after)
    if len(pieces) > 1 and before_parts == [joined[s:e] for s, e in pieces] and len(after_parts) == len(before_parts):
        # 줄바꿈으로 문단을 나눠 보냈다 — 문단끼리 비교해 바뀐 문단 하나만 고친다.
        changed = [i for i, (old, new) in enumerate(zip(before_parts, after_parts, strict=True)) if old != new]
        if len(changed) > 1:
            raise WorkerError(422, "EDIT_NOT_FOUND", f"edit {number}: the changed text spans several paragraphs; send one edit per paragraph")
        if changed:
            old, new = before_parts[changed[0]], after_parts[changed[0]]
            piece_start, _ = pieces[changed[0]]
            prefix, suffix = _widen(old, *_unchanged_ends(old, new))
            return _replace_in_paragraph(paragraphs, texts, piece_start + prefix, piece_start + len(old) - suffix,
                                         new[prefix:len(new) - suffix], number)

    prefix, suffix = _unchanged_ends(target, new_text)
    if prefix + suffix == len(target) < len(new_text):
        # 순수한 끼워 넣기. 끼울 글을 한 글자씩 앞으로 밀어도 같은 결과가 되는 범위가 문단 사이 공백을 넘나들면,
        # 앞 문단 끝에 붙일지 다음 문단 앞에 붙일지 갈리지 않는다.
        inserted, latest = new_text[prefix:len(new_text) - suffix], match_start + prefix
        earliest = latest
        while earliest > match_start and joined[earliest - 1] == inserted[-1]:
            inserted, earliest = inserted[-1] + inserted[:-1], earliest - 1
        if any(earliest <= boundary < latest for boundary in boundaries):
            raise WorkerError(422, "EDIT_AT_PARAGRAPH_BOUNDARY",
                              f"edit {number}: the text is inserted at a paragraph boundary, so it is unclear which paragraph it belongs to")
    prefix, suffix = _widen(target, prefix, suffix)
    return _replace_in_paragraph(paragraphs, texts, match_start + prefix, match_end - suffix,
                                 new_text[prefix:len(new_text) - suffix], number)


def _widen(old: str, prefix: int, suffix: int) -> tuple[int, int]:
    """바꿀 글이 비면(끼워 넣기·같은 글) 한 글자를 되돌려, 끼울 자리를 글자 하나로 잡는다."""
    if prefix + suffix >= len(old):
        if suffix:
            suffix -= 1
        else:
            prefix -= 1
    return prefix, suffix


def _replace_in_paragraph(paragraphs: list[Paragraph], texts: list[tuple[int, str, list[int]]],
                          region_start: int, region_end: int, replacement: str, number: int) -> tuple[int, str]:
    """이어 붙인 글의 [region_start, region_end)가 한 문단 안이면 그 문단에서 바꾸고, 문단 위치와 바꾸기 전 글을 돌려준다."""
    offset = 0
    for index, normalized, positions in texts:
        if offset <= region_start and region_end <= offset + len(normalized):
            paragraph = paragraphs[index]
            original = _text(paragraph)
            _replace_range(paragraph, positions[region_start - offset], positions[region_end - offset - 1] + 1, replacement)
            return index, original
        offset += len(normalized) + 1
    raise WorkerError(422, "EDIT_NOT_FOUND", f"edit {number}: the changed text spans several paragraphs; send one edit per paragraph")


def _lines(text: str) -> list[str]:
    """줄바꿈으로 나눈 줄마다 공백을 줄이고, 빈 줄은 뺀다."""
    return [line for line in (_normalize(raw)[0] for raw in text.splitlines()) if line]


def _unchanged_ends(old: str, new: str) -> tuple[int, int]:
    """old와 new의 앞쪽·뒤쪽에서 같은 글자 수. 둘을 더해도 짧은 쪽 길이를 넘지 않는다."""
    limit = min(len(old), len(new))
    prefix = 0
    while prefix < limit and old[prefix] == new[prefix]:
        prefix += 1
    suffix = 0
    while suffix < limit - prefix and old[-1 - suffix] == new[-1 - suffix]:
        suffix += 1
    return prefix, suffix


def _replace_range(paragraph: Paragraph, start: int, end: int, replacement: str) -> None:
    """run 글자를 이어 붙인 위치 [start, end)를 replacement로 바꾼다. 시작 run에 넣고, 걸친 나머지 run에서는 지운다."""
    offset = 0
    first = None
    for run in paragraph.runs:
        text = run.text
        run_start, run_end = offset, offset + len(text)
        offset = run_end
        if run_end <= start or run_start >= end:
            continue
        keep_before = text[: max(start - run_start, 0)] if first is None else ""
        keep_after = text[end - run_start:] if end <= run_end else ""
        if first is None:
            first = run
            run.text = keep_before + replacement + keep_after
        else:
            run.text = keep_after


def _normalize(text: str) -> tuple[str, list[int]]:
    """공백 묶음을 공백 하나로 줄이고 앞뒤 공백을 뺀 글과, 그 글자마다 원래 글에서의 위치를 돌려준다."""
    characters: list[str] = []
    positions: list[int] = []
    for position, character in enumerate(text):
        if character.isspace():
            if characters and characters[-1] != " ":
                characters.append(" ")
                positions.append(position)
        else:
            characters.append(character)
            positions.append(position)
    if characters and characters[-1] == " ":
        characters.pop()
        positions.pop()
    return "".join(characters), positions


def _text(paragraph: Paragraph) -> str:
    # paragraph.text는 하이퍼링크 글자도 포함하지만 runs에는 없다. 고칠 수 있는 글자(runs)만 비교한다.
    return "".join(run.text for run in paragraph.runs)


def _paragraphs(document: DocxDocument) -> Iterator[Paragraph]:
    yield from document.paragraphs
    for table in document.tables:
        yield from _table_paragraphs(table)


def _table_paragraphs(table: Table) -> Iterator[Paragraph]:
    for row in table.rows:
        for cell in row.cells:
            yield from cell.paragraphs
            for nested in cell.tables:
                yield from _table_paragraphs(nested)


def _append_comparison_table(document: DocxDocument, changes: list[tuple[str, str]]) -> None:
    document.add_page_break()
    try:
        document.add_heading(TABLE_TITLE, level=1)
    except KeyError:  # 원본에 제목 스타일이 없으면 굵은 문단으로 쓴다.
        document.add_paragraph().add_run(TABLE_TITLE).bold = True
    table = document.add_table(rows=1, cols=2)
    try:
        table.style = "Table Grid"
    except (KeyError, ValueError):
        pass
    table.rows[0].cells[0].text = "현행"
    table.rows[0].cells[1].text = "개정"
    for before, after in changes:
        cells = table.add_row().cells
        cells[0].text = before
        cells[1].text = after
