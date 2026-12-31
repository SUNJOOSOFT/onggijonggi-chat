/********************************************************
 파일명 : meeting-form.ts (components/collab)
 설 명 : 회의 기록 창(이슈 #620)에서 사람이 고치는 폼. 서버가 준 기록 위에 내가 바꾼 것을 얹는 규칙과, 그사이 남이 바꾼 기록에는 얹지 않고
 "내가 쓰던 글"로 따로 두는 규칙을 순수 함수로 둔다.
 *********************************************************/

import type {
  Meeting,
  MeetingDraftLine,
  MeetingLine,
  MeetingLineKind,
  MeetingLineRef,
  MeetingLineText,
  MeetingSave,
} from '@/lib/api/meetings';
import type { AgentKey } from '@/lib/collab/agents';
import { generateUUID } from '@/lib/utils';
import { fits, oneLine } from './room-memories';

/** 고를 수 있는 전문가. 서버가 돌려주는 순서와 같다. */
export const EXPERTS: readonly AgentKey[] = ['sol', 'fin', 'law'];
export const NAME_LIMIT = 60;
const TEXT_LIMIT = 300;

/** null은 아직 고르지 않음, 비어 있으면 맡을 전문가 없음. */
export type Experts = string[] | null;

export interface FormLine {
  /** 초안이면 key, 남긴 줄이면 줄 id, 더한 줄이면 새 id. */
  id: string;
  from: 'DRAFT' | 'SAVED' | 'WRITTEN';
  kind: MeetingLineKind;
  text: string;
  reason: string;
  rejected: { text: string; reason: string }[];
  since: string;
  owner: string;
  due: string;
  /** 이 줄만 따로 고른 전문가. undefined면 안건의 전문가를 따른다. */
  own: Experts | undefined;
  removed: boolean;
  linked: boolean;
  /** 남긴 뒤 기억으로도 보낼 줄로 골랐는가. */
  remember: boolean;
  /** 고치는 칸을 폈는가. */
  open: boolean;
  /** 서버가 준 줄. 고쳤는지 견주고 이어짐을 보인다. 더한 줄이면 null이다. */
  base: MeetingDraftLine | MeetingLine | null;
}

/** 이름은 치는 동안 바뀌므로 묶음은 id로 가린다. */
export interface FormTopic {
  id: string;
  topic: string;
  agents: Experts;
  lines: FormLine[];
}

/** 안건에서 떼어 둔, 내가 쓰던 줄. own에는 그때의 전문가가 있다. */
export interface KeptLine {
  topic: string;
  line: FormLine;
}

/** 이미 남긴 줄을 바꾸기로 고른 것. */
export interface Replaced {
  /** 고를 때 본 남긴 줄. 그사이 달라졌으면 다시 고르게 한다. */
  saved: MeetingLineRef;
  /** 초안의 글 대신 보낼, 내가 쓰던 글. */
  mine: KeptLine | null;
}

export interface MeetingForm {
  topics: FormTopic[];
  /** 초안의 key마다. */
  replaced: Record<string, Replaced>;
  /** 남긴 글이 그사이 바뀌어 고른 것을 푼 key. */
  unpicked: string[];
}

export const EMPTY_FORM: MeetingForm = {
  topics: [],
  replaced: {},
  unpicked: [],
};

type Words = Omit<MeetingLineText, 'agents'>;

const blank = (text: string | null) => oneLine(text ?? '') || null;

/** 서버가 저장하는 모양으로 다듬은 글. */
function wordsOf(
  topic: string,
  line: Omit<MeetingLineText, 'topic' | 'agents'>,
): Words {
  const { kind } = line;
  return {
    topic: oneLine(topic),
    kind,
    text: oneLine(line.text),
    reason: blank(line.reason),
    rejected: line.rejected
      .map(({ text, reason }) => ({
        text: oneLine(text),
        reason: blank(reason),
      }))
      .filter(({ text, reason }) => text || reason),
    since: kind === 'DECIDED' ? line.since || null : null,
    owner: kind === 'TODO' ? blank(line.owner) : null,
    due: kind === 'TODO' ? line.due || null : null,
  };
}

const same = (a: unknown, b: unknown) =>
  JSON.stringify(a) === JSON.stringify(b);
const sameWords = (a: Words, b: MeetingLineText) =>
  same(a, wordsOf(b.topic, b));
/** 기억의 상태만 바뀐 것은 남긴 글이 바뀐 것이 아니다. */
const sameSaved = (a: MeetingLineRef | null, b: MeetingLineRef) =>
  same({ ...a, memory: null }, { ...b, memory: null });
const sorted = (agents: Experts) =>
  agents && EXPERTS.filter((key) => agents.includes(key));
const sameName = (a: string, b: string) => oneLine(a) === oneLine(b);

export const expertsOf = (topic: FormTopic, line: FormLine): Experts =>
  line.own === undefined ? topic.agents : line.own;

/** 이 줄을 폼에서 고쳤거나 직접 썼는가. */
function isMine({ topic, line }: KeptLine): boolean {
  const words = wordsOf(topic, line);
  return line.base === null
    ? Boolean(words.text || words.reason || words.owner)
    : !sameWords(words, line.base);
}

// ------------------------------------------------------------------ 폼 만들기

function lineOf(
  id: string,
  from: FormLine['from'],
  base: MeetingDraftLine | MeetingLine,
): FormLine {
  return {
    id,
    from,
    kind: base.kind,
    text: base.text,
    reason: base.reason ?? '',
    rejected: base.rejected.map(({ text, reason }) => ({
      text,
      reason: reason ?? '',
    })),
    since: base.since ?? '',
    owner: base.owner ?? '',
    due: base.due ?? '',
    own: undefined,
    removed: false,
    linked: true,
    remember: false,
    open: false,
    base,
  };
}

export const writtenLine = (): FormLine => ({
  id: generateUUID(),
  from: 'WRITTEN',
  kind: 'DECIDED',
  text: '',
  reason: '',
  rejected: [],
  since: '',
  owner: '',
  due: '',
  own: undefined,
  removed: false,
  linked: true,
  remember: false,
  open: true,
  base: null,
});

export const newTopic = (
  topic: string,
  agents: Experts,
  lines: FormLine[],
): FormTopic => ({ id: generateUUID(), topic, agents, lines });

/** 서버가 준 줄을 같은 이름의 안건에 더하고, 없으면 새 안건으로 묶는다. */
function grouped(topics: FormTopic[], added: FormLine[]): FormTopic[] {
  const result = topics.map((topic) => ({ ...topic, lines: [...topic.lines] }));
  const names = new Set(added.map(({ base }) => base?.topic ?? ''));
  for (const name of names) {
    const lines = added.filter(({ base }) => base?.topic === name);
    let topic = result.find((each) => sameName(each.topic, name));
    if (!topic) {
      // 초안의 할 일에는 권한 전문가가 없다. 안건의 전문가를 따른다.
      const first = lines.find(({ kind }) => kind !== 'TODO') ?? lines[0];
      topic = newTopic(name, first.base?.agents ?? null, []);
      result.push(topic);
    }
    const { agents } = topic;
    topic.lines.push(
      ...lines.map((line) => {
        const own = line.base?.agents ?? null;
        if (same(own, agents) || (own === null && line.kind === 'TODO'))
          return line;
        return { ...line, own, open: own === null };
      }),
    );
  }
  return result;
}

/** 남긴 기록을 고치는 폼. */
export const savedForm = (meeting: Meeting): MeetingForm => ({
  ...EMPTY_FORM,
  topics: grouped(
    [],
    meeting.lines.map((line) => lineOf(line.id, 'SAVED', line)),
  ),
});

/** 초안의 폼. 다시 읽은 초안이면 앞의 폼에서 내가 바꾼 것을 그대로 둔다. */
export function draftForm(meeting: Meeting, form: MeetingForm): MeetingForm {
  const draft = new Map(meeting.draft.map((line) => [line.key, line]));
  const topics = form.topics
    .map((topic) => ({
      ...topic,
      lines: topic.lines.flatMap((line) => {
        if (line.from !== 'DRAFT') return [line];
        const base = draft.get(line.id);
        if (!base || base.match === 'SAME') return [];
        const before = (line.base as MeetingDraftLine).previous?.lineId;
        return [
          {
            ...line,
            base,
            linked: line.linked || base.previous?.lineId !== before,
          },
        ];
      }),
    }))
    .filter(({ lines }) => lines.length > 0);
  const known = new Set(
    topics.flatMap(({ lines }) => lines.map(({ id }) => id)),
  );
  const next: MeetingForm = {
    topics: grouped(
      topics,
      meeting.draft
        .filter(({ key, match }) => match === 'NEW' && !known.has(key))
        .map((line) => lineOf(line.key, 'DRAFT', line)),
    ),
    replaced: {},
    unpicked: [],
  };
  let result = next;
  for (const [key, picked] of Object.entries(form.replaced)) {
    const line = draft.get(key);
    if (!line) continue;
    if (line.match === 'NEW') {
      if (picked.mine) result = placed(result, meeting, picked.mine);
    } else if (sameSaved(line.saved, picked.saved))
      result.replaced[key] = picked;
    else result.unpicked.push(key);
  }
  return result;
}

// ------------------------------------------------------------------ 이미 남긴 줄 바꾸기

/**
 * 이미 남긴 줄을 바꾸면 남을 글. 새 초안에 이유나 고르지 않은 안이 없으면 남긴 것을 지키고, 안건 이름과 전문가는 늘 남긴 것이다.
 * 내가 쓰던 글이 있으면 내가 고친 칸을 그 위에 얹는다.
 */
export function replacementOf(
  line: MeetingDraftLine,
  mine: KeptLine | null,
): MeetingLineText {
  const saved = line.saved as MeetingLineRef;
  const merged = {
    ...wordsOf(saved.topic, {
      ...line,
      reason: line.reason ?? saved.reason,
      rejected: line.rejected.length > 0 ? line.rejected : saved.rejected,
    }),
    agents: saved.agents,
  };
  if (!mine?.line.base) return merged;
  const { base } = mine.line;
  const before = wordsOf(base.topic, base);
  const written = Object.entries(wordsOf(mine.topic, mine.line)).filter(
    ([field, value]) => !same(value, before[field as keyof Words]),
  );
  return { ...merged, ...Object.fromEntries(written) };
}

// ------------------------------------------------------------------ 보내기

/** 남길 줄. 보내는 순서다. */
export const linesOf = (form: MeetingForm) =>
  form.topics.flatMap((topic) =>
    topic.lines
      .filter(({ removed }) => !removed)
      .map((line) => ({ topic, line })),
  );
export const picksOf = (meeting: Meeting, form: MeetingForm) =>
  meeting.draft.filter(({ key }) => form.replaced[key]);

export function saveOf(meeting: Meeting, form: MeetingForm): MeetingSave {
  return {
    version: meeting.version,
    ...(meeting.status === 'SAVED' ? {} : { basis: meeting.basis }),
    lines: linesOf(form).map(({ topic, line }) => ({
      ...(line.from === 'DRAFT' && { key: line.id, linked: line.linked }),
      ...(line.from === 'SAVED' && { id: line.id, linked: line.linked }),
      ...wordsOf(topic.topic, line),
      agents: sorted(expertsOf(topic, line)),
    })),
    replacements: picksOf(meeting, form).map((line) => ({
      key: line.key,
      lineId: (line.saved as MeetingLineRef).lineId,
      ...replacementOf(line, form.replaced[line.key].mine),
    })),
  };
}

/** 줄 하나를 닫거나 다시 여는 요청. 보낸 것이 전부라 나머지 줄도 받은 그대로 보낸다. */
export const closingOf = (
  { version, lines }: Meeting,
  id: string,
  closed: boolean,
): MeetingSave => ({
  version,
  lines: lines.map((line) => ({
    id: line.id,
    ...wordsOf(line.topic, line),
    agents: line.agents,
    ...(line.id === id && { closed }),
  })),
  replacements: [],
});

/** 고치는 창에서 무엇이든 바꿨는가. 묶으면서 순서가 달라질 수 있어 줄마다 견준다. */
export function isChanged(meeting: Meeting, form: MeetingForm): boolean {
  const { lines } = saveOf(meeting, form);
  const saved = new Map(meeting.lines.map((line) => [line.id, line]));
  return (
    lines.length !== meeting.lines.length ||
    lines.some(({ id, linked, ...sent }) => {
      const line = saved.get(id ?? '');
      return (
        !line ||
        !sameWords(wordsOf(sent.topic, sent), line) ||
        !same(sent.agents, sorted(line.agents)) ||
        (linked === false && line.previous !== null)
      );
    })
  );
}

/** 보낸 것이 그대로 남아 있는가. 응답을 받지 못했을 때 내 것이 남았는지 본다. 바꾸기는 다른 기록에 남아 여기서 알 수 없다. */
export function isSaved(sent: MeetingSave, now: Meeting): boolean {
  return (
    now.status === 'SAVED' &&
    now.version === sent.version + 1 &&
    sent.replacements.length === 0 &&
    sent.lines.length > 0 &&
    sent.lines.length === now.lines.length &&
    sent.lines.every(
      (line, index) =>
        sameWords(wordsOf(line.topic, line), now.lines[index]) &&
        same(line.agents, sorted(now.lines[index].agents)) &&
        (line.linked !== false || now.lines[index].previous === null),
    )
  );
}

/** 전문가를 아직 고르지 않은 자리의 수. */
export const unchosen = (form: MeetingForm) => blanksOf(form).length;

function blanksOf(form: MeetingForm): { at: string; line: string | null }[] {
  return form.topics.flatMap((topic) => {
    const lines = topic.lines.filter(({ removed }) => !removed);
    return [
      ...(topic.agents === null && lines.some(({ own }) => own === undefined)
        ? [{ at: `${topic.id}:experts`, line: null }]
        : []),
      ...lines
        .filter(({ own }) => own === null)
        .map(({ id }) => ({ at: `${id}:experts`, line: id })),
    ];
  });
}

export interface Problem {
  message: string;
  /** 채울 칸. */
  at: string | null;
  /** 그 칸이 든 줄. 접혀 있으면 편다. */
  line: string | null;
}

/** 남길 수 없는 까닭의 첫 하나. */
export function problemOf(meeting: Meeting, form: MeetingForm): Problem | null {
  const blanks = blanksOf(form);
  if (blanks.length > 0)
    return {
      ...blanks[0],
      message: `맡을 전문가를 골라 주세요. ${blanks.length}개 남았어요.`,
    };
  const lines = linesOf(form);
  const long = (text: string, limit: number) =>
    Array.from(oneLine(text)).length > limit;
  const topic = lines.find(
    (each) => !oneLine(each.topic.topic) || long(each.topic.topic, NAME_LIMIT),
  )?.topic;
  if (topic)
    return {
      message: '안건 이름을 60자 안에서 적어 주세요.',
      at: `${topic.id}:topic`,
      line: null,
    };
  const find = (
    field: string,
    message: string,
    wrong: (line: FormLine) => boolean,
  ): Problem | null => {
    const found = lines.find(({ line }) => wrong(line))?.line;
    return found
      ? { message, at: `${found.id}:${field}`, line: found.id }
      : null;
  };
  return (
    find(
      'text',
      '내용을 300자 안에서 적어 주세요.',
      ({ text }) => !fits(text),
    ) ??
    find(
      'rejected',
      '고르지 않은 안을 적거나 그 안을 빼 주세요.',
      ({ rejected }) =>
        rejected.some(({ text, reason }) => !oneLine(text) && oneLine(reason)),
    ) ??
    find('reason', '이유는 300자까지 적을 수 있어요.', ({ reason }) =>
      long(reason, TEXT_LIMIT),
    ) ??
    find(
      'rejected',
      '고르지 않은 안은 300자까지 적을 수 있어요.',
      ({ rejected }) =>
        rejected.some(
          ({ text, reason }) =>
            long(text, TEXT_LIMIT) || long(reason, TEXT_LIMIT),
        ),
    ) ??
    find(
      'owner',
      '담당은 60자까지 적을 수 있어요.',
      ({ kind, owner }) => kind === 'TODO' && long(owner, NAME_LIMIT),
    ) ??
    nothingLeft(meeting, form)
  );
}

function nothingLeft(meeting: Meeting, form: MeetingForm): Problem | null {
  if (linesOf(form).length + picksOf(meeting, form).length > 0) return null;
  const message =
    meeting.status !== 'SAVED'
      ? '남길 것이 없어요. 줄을 더하거나 바꿀 안건을 골라 주세요.'
      : meeting.lines.length === 0
        ? '남길 것이 없어요. 줄을 더해 주세요.'
        : meeting.deletable
          ? '줄을 모두 빼려면 [회의 기록]에서 기록을 지워 주세요.'
          : '줄을 모두 뺄 수는 없어요. 기록은 남긴 사람이나 관리자가 지울 수 있어요.';
  return { message, at: null, line: null };
}

// ------------------------------------------------------------------ 내가 쓰던 글

/**
 * 지금 기록(now)에 얹을 수 없어 따로 둘 내 글. 초안이면 폼에 살아남지 못하는 것만이다: 초안에서 없어졌거나 이미 남긴 것이 된 줄과,
 * 남긴 글이 바뀌어 고른 것을 푼 줄. 지금 기록에 이미 같은 글이 있으면 뺀다.
 */
export function keptLines(form: MeetingForm, now: Meeting): KeptLine[] {
  if (now.status === 'DRAFTING' || now.status === 'FAILED') return [];
  const lines = linesOf(form).map(({ topic, line }) => ({
    topic: topic.topic,
    line: { ...line, own: expertsOf(topic, line) },
  }));
  const picked = Object.entries(form.replaced).flatMap(
    ([key, { saved, mine }]) => (mine ? [{ key, saved, mine }] : []),
  );
  if (now.status === 'DRAFTED') {
    const draft = new Map(now.draft.map((line) => [line.key, line]));
    const savedOf = (key: string) => draft.get(key)?.saved ?? null;
    return [
      ...lines.filter(
        ({ line }) =>
          line.from === 'DRAFT' && (!draft.has(line.id) || savedOf(line.id)),
      ),
      ...picked
        .filter(({ key, saved }) => {
          const present = savedOf(key);
          return !draft.has(key) || (present && !sameSaved(present, saved));
        })
        .map(({ mine }) => mine),
    ].filter((kept) => {
      const saved = savedOf(kept.line.id);
      return (
        isMine(kept) &&
        !(saved && sameWords(wordsOf(kept.topic, kept.line), saved))
      );
    });
  }
  return [...lines, ...picked.map(({ mine }) => mine)].filter(
    (kept) =>
      isMine(kept) &&
      !now.lines.some((line) =>
        sameWords(wordsOf(kept.topic, kept.line), line),
      ),
  );
}

/** 겹침이 이어져도 같은 글을 두 번 두지 않는다. */
export function moreKept(kept: KeptLine[], added: KeptLine[]): KeptLine[] {
  const id = ({ topic, line }: KeptLine) =>
    JSON.stringify([line.id, wordsOf(topic, line)]);
  const known = new Set(kept.map(id));
  return [...kept, ...added.filter((each) => !known.has(id(each)))];
}

/** 쓰던 글이 들어갈 지금 줄의 id나 초안의 key. 없으면 null이고, 그때만 줄로 더한다. */
export function placeOf({ line }: KeptLine, now: Meeting): string | null {
  if (line.from === 'WRITTEN' || line.base === null) return null;
  if (now.status !== 'SAVED')
    return now.draft.some(({ key }) => key === line.id) ? line.id : null;
  if (line.from === 'SAVED')
    return now.lines.some(({ id }) => id === line.id) ? line.id : null;
  // 남이 같은 초안을 남겼으면 초안의 글이 그대로인 줄이 그 줄이다. 글이 같은 할 일이 여럿일 수 있어 안건과 담당도 본다.
  const { kind, text, topic, owner } = line.base;
  const found = now.lines.filter(
    (each) =>
      each.kind === kind &&
      oneLine(each.text) === oneLine(text) &&
      sameName(each.topic, topic) &&
      blank(each.owner) === blank(owner),
  );
  return found.length === 1 ? found[0].id : null;
}

/** 쓰던 글을 폼에 넣는다. 들어갈 줄이 있으면 내가 고친 칸만 바꾸고, 남이 고친 칸과 전문가, 이어짐은 그 줄의 것을 둔다. */
export function placed(
  form: MeetingForm,
  now: Meeting,
  kept: KeptLine,
): MeetingForm {
  const place = placeOf(kept, now);
  const saved = now.draft.find(({ key }) => key === place)?.saved;
  if (place && saved)
    return {
      ...form,
      replaced: { ...form.replaced, [place]: { saved, mine: kept } },
      unpicked: form.unpicked.filter((key) => key !== place),
    };
  const { kind, text, reason, rejected, since, owner, due } = kept.line;
  const words = { kind, text, reason, rejected, since, owner, due };
  for (const topic of form.topics) {
    const target = topic.lines.find(({ id }) => id === place);
    if (!target) continue;
    const base = kept.line.base as MeetingDraftLine | MeetingLine;
    const before = lineOf('', 'DRAFT', base);
    const mine = Object.entries(words).filter(
      ([field, value]) => !same(value, before[field as keyof typeof words]),
    );
    const line = {
      ...target,
      ...Object.fromEntries(mine),
      removed: false,
      open: true,
    };
    if (sameName(kept.topic, base.topic) || sameName(kept.topic, topic.topic))
      return withTopic(form, withLine(topic, line));
    // 안건 이름도 고쳤으면 이 줄만 옮긴다. 이름을 바꾸면 옆줄의 안건까지 바뀐다.
    const rest = form.topics
      .map((each) => ({
        ...each,
        lines: each.lines.filter(({ id }) => id !== place),
      }))
      .filter(({ lines }) => lines.length > 0);
    return joined({ ...form, topics: rest }, kept.topic, {
      ...line,
      own: expertsOf(topic, target),
    });
  }
  return joined(form, kept.topic, {
    ...writtenLine(),
    ...words,
    own: kept.line.own,
  });
}

/** 줄을 같은 이름의 안건이나 새 안건에 넣는다. own에는 이 줄의 전문가가 있다. */
function joined(form: MeetingForm, name: string, line: FormLine): MeetingForm {
  const topic = form.topics.find((each) => sameName(each.topic, name));
  if (!topic)
    return {
      ...form,
      topics: [
        ...form.topics,
        newTopic(name, line.own ?? null, [{ ...line, own: undefined }]),
      ],
    };
  const own = same(line.own, topic.agents) ? undefined : line.own;
  return withTopic(form, {
    ...topic,
    lines: [...topic.lines, { ...line, own }],
  });
}

export const withTopic = (
  form: MeetingForm,
  topic: FormTopic,
): MeetingForm => ({
  ...form,
  topics: form.topics.map((each) => (each.id === topic.id ? topic : each)),
});

export const withLine = (topic: FormTopic, line: FormLine): FormTopic => ({
  ...topic,
  lines: topic.lines.map((each) => (each.id === line.id ? line : each)),
});
