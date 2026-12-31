/********************************************************
 파일명 : meetings.ts (mocks)
 설 명 : 회의 기록 목업(이슈 #620). 초안은 읽을 때마다 한 걸음씩 나아가고, 남기기와 지우기의 거절은 실 서버와 같게 한다. 내용은 모두
 지어낸 것이다.
 *********************************************************/

import type { KnowledgeMark } from '@/lib/api/knowledge';
import type {
  Meeting,
  MeetingDraftLine,
  MeetingLine,
  MeetingLineKind,
  MeetingLineRef,
  MeetingLineText,
  MeetingMemory,
  MeetingMemorySend,
  MeetingMemorySent,
  MeetingRelation,
  MeetingSave,
  MeetingSaveLine,
} from '@/lib/api/meetings';
import type { MeetingRef } from '@/lib/api/thread-history';
import { ERROR_MID_THREAD_ID, NORMAL_THREAD_ID, roomAccess } from './rooms';

const ME = '나';
const AGENTS = ['sol', 'fin', 'law'];

/** talk는 이 줄이 나온 대화다. 같으면 이미 남긴 줄로 본다. 실 서버는 원문 메시지의 번호로 가린다. */
interface Seed extends MeetingLineText {
  key: string;
  talk: string;
  /** 이어지는 지난 줄의 대화. */
  before?: string;
  /** 같은 대화에서 나온 지난 줄의 대화. */
  near?: string;
}
interface StoredLine {
  id: string;
  text: MeetingLineText;
  talk: string | null;
  previous: string | null;
  date: string;
  closed: { by: string; at: string } | null;
  /** 이 줄에서 보낸 기억. 보낸 순서다. */
  memories: string[];
}
interface StoredMemory {
  id: string;
  text: string;
  agents: KnowledgeMark[];
  since: string | null;
  status: 'CANDIDATE' | 'CONFIRMED' | 'REJECTED' | 'CANCELLED';
  mine: boolean;
  /** 함께 쓰게 해 달라는 요청이다. */
  share: boolean;
  savedOn: string;
}
interface Stored {
  meeting: Omit<
    Meeting,
    'basis' | 'memorySavable' | 'deletable' | 'draft' | 'lines'
  >;
  /** 초안을 읽은 횟수. */
  step: number;
  fails: boolean;
  lines: StoredLine[];
}

const line = (
  topic: string,
  kind: MeetingLineKind,
  text: string,
  agents: string[] | null,
  more: Partial<MeetingLineText> = {},
): MeetingLineText => ({
  topic,
  kind,
  text,
  agents,
  reason: null,
  rejected: [],
  since: null,
  owner: null,
  due: null,
  ...more,
});

const DRAFT: Seed[] = [
  {
    key: 'd1',
    talk: 'supplies',
    ...line('비품 구매 방법', 'DECIDED', '분기마다 한 번에 산다', ['fin'], {
      reason: '낱개로 사면 배송비가 더 든다',
      rejected: [{ text: '달마다 산다', reason: '서류가 세 배로 는다' }],
      since: '2027-01-01',
    }),
  },
  {
    key: 'd2',
    talk: 'cost-again',
    before: 'cost',
    ...line(
      '외주 용역비 승인 기준',
      'DECIDED',
      '3,000만 원부터 재무실장이 승인한다',
      ['fin'],
      { reason: '2,000만 원부터는 건수가 너무 많다', since: '2027-01-01' },
    ),
  },
  {
    key: 'd3',
    talk: 'archive-again',
    before: 'archive',
    ...line(
      '옛 자료를 옮기는 범위',
      'OPEN',
      '3년 치로 모이는 중이지만 비용을 보고 정하기로 함',
      null,
    ),
  },
  {
    key: 'd4',
    talk: 'quote',
    ...line('옛 자료를 옮기는 범위', 'TODO', '견적 받기', null, {
      owner: '이도윤 과장',
      due: '2027-01-08',
    }),
  },
  {
    key: 'd5',
    talk: 'training',
    ...line(
      '교육비 한도',
      'DECIDED',
      '한 사람에 한 해 60만 원까지 지원한다',
      ['fin'],
      { since: '2027-01-01' },
    ),
  },
  {
    key: 'd6',
    talk: 'room',
    ...line('회의실 예약', 'DECIDED', '하루 전까지 예약한다', null),
  },
  {
    key: 'd7',
    talk: 'event-place',
    near: 'event',
    ...line('송년회 장소', 'OPEN', '회사 근처와 강가 가운데 못 정함', []),
  },
];

const memory = (
  id: string,
  text: string,
  agents: KnowledgeMark[],
  status: StoredMemory['status'],
  mine: boolean,
): StoredMemory => ({
  id,
  text,
  agents,
  since: null,
  status,
  mine,
  share: false,
  savedOn: '2026-12-22',
});
/** 정상 방에 처음부터 있는 기억. 마지막 것은 회의 기록에서 보낸 것이 아니다. */
const lastMemories = (): StoredMemory[] => [
  memory(
    'mock-cost',
    '외주 용역비는 2,000만 원부터 재무실장이 승인한다',
    ['fin', 'law'],
    'CONFIRMED',
    false,
  ),
  memory(
    'mock-training',
    '교육비는 한 사람에 한 해 50만 원까지 지원한다',
    ['fin'],
    'REJECTED',
    true,
  ),
  memory(
    'mock-room',
    '회의실은 하루 전까지 예약한다',
    ['common'],
    'CANDIDATE',
    true,
  ),
  memory(
    'mock-supplies',
    '비품은 달마다 한 번 산다',
    ['law'],
    'CONFIRMED',
    false,
  ),
];
/** 이 말이 함께 들어 있으면 비슷한 기억으로 본다. 실 서버는 뜻으로 견준다. */
const ALIKE = ['용역비', '비품', '교육비', '회의실'];

/** 정상 방에 처음부터 있는 지난 회의. */
function lastMeeting(): Stored {
  const saved = (
    talk: string | null,
    text: MeetingLineText,
    ...memories: string[]
  ): StoredLine => ({
    memories,
    id: crypto.randomUUID(),
    text,
    talk,
    previous: null,
    date: '2026-12-22',
    closed: null,
  });
  return {
    meeting: {
      ...started('mock-last-minutes', '2026-12-22T05:00:00Z', 34),
      status: 'SAVED',
      version: 2,
      progress: null,
      savedBy: '김서연 대리',
      savedAt: '2026-12-22T06:00:00Z',
    },
    step: 0,
    fails: false,
    lines: [
      saved(
        'cost',
        line(
          '외주 용역비 승인 기준',
          'DECIDED',
          '2,000만 원부터 재무실장이 승인한다',
          ['fin'],
        ),
        'mock-cost',
      ),
      saved(
        'training',
        line(
          '교육비 한도',
          'DECIDED',
          '한 사람에 한 해 50만 원까지 지원한다',
          ['fin', 'law'],
          {
            reason: '작년에 쓴 돈의 평균에 맞춘다',
            rejected: [{ text: '100만 원', reason: '예산을 넘는다' }],
            since: '2027-01-01',
          },
        ),
        'mock-training',
      ),
      saved(
        'room',
        line('회의실 예약', 'DECIDED', '하루 전까지 예약한다', [], {
          reason: '당일 예약이 겹쳤다',
        }),
        'mock-room',
      ),
      saved(
        'archive',
        line('옛 자료를 옮기는 범위', 'OPEN', '3년 치와 5년 치로 의견이 갈림', [
          'fin',
        ]),
      ),
      saved(
        'event',
        line('송년회 날짜', 'OPEN', '넷째 주와 다섯째 주 가운데 못 정함', []),
      ),
      saved(
        null,
        line('회의실 예약', 'TODO', '예약표 만들기', [], {
          owner: '박지훈 과장',
          due: '2026-12-31',
        }),
      ),
    ],
  };
}

function started(
  answerId: string,
  firstAt: string,
  messages: number,
): Stored['meeting'] {
  return {
    id: crypto.randomUUID(),
    answerId,
    status: 'DRAFTING',
    version: 0,
    progress: { done: 0, total: 0 },
    skipped: 0,
    range: {
      firstAt,
      lastAt: new Date(Date.parse(firstAt) + 17 * 60_000).toISOString(),
      messages,
      unread: null,
    },
    grade: 'NORMAL',
    savedBy: null,
    savedAt: null,
    updatedBy: null,
    updatedAt: null,
    deletedBy: null,
    deletedAt: null,
  };
}

const now = () => new Date().toISOString();
/** 서울의 날짜. */
const dayOf = (iso: string) =>
  new Date(Date.parse(iso) + 9 * 3_600_000).toISOString().slice(0, 10);
const refused = (status: number, code: string) =>
  Response.json({ error: { code } }, { status });
const invalid = () => refused(400, 'MEETING_LINE_INVALID');
const conflict = () => refused(409, 'MEETING_STATE_CONFLICT');
/** 오늘 뒤에 시작하면 그날. 실 서버처럼 서울의 날로 센다. */
function startOf(since: string | null): string | null {
  const today = new Date(Date.now() + 9 * 60 * 60 * 1000)
    .toISOString()
    .slice(0, 10);
  return since && since > today ? since : null;
}
/** 둘을 합친 전문가. 공통이 있으면 공통만 남는다. */
function together(...marks: KnowledgeMark[]): KnowledgeMark[] {
  const all: KnowledgeMark[] = ['common', 'sol', 'fin', 'law'];
  return marks.includes('common')
    ? ['common']
    : all.filter((mark) => marks.includes(mark));
}
const memoryConflict = () => refused(409, 'MEMORY_STATE_CONFLICT');
const missing = () => refused(404, 'NOT_FOUND');

export class MeetingsMock {
  private rooms = new Map<string, Stored[]>();
  private memories = new Map<string, StoredMemory[]>();
  /** 이미 처리한 보내기. 응답을 잃고 다시 보내도 한 번만 한다. */
  private done = new Set<string>();

  /** 답변에 달린, 지우지 않은 기록. */
  refOf(thread: string, answerId: string): MeetingRef | null {
    const found = this.live(thread, answerId)?.meeting;
    return found ? { id: found.id, status: found.status } : null;
  }

  async handle(request: Request, segments: string[]): Promise<Response> {
    const [thread, collection, id, operation, lineId, last] = segments;
    if (
      !['meetings', 'memories'].includes(collection) ||
      !/^[a-f0-9-]{36}$/i.test(thread ?? '') ||
      roomAccess(thread) === 'deny'
    )
      return missing();
    const room = this.room(thread);
    const { method } = request;
    if (collection === 'memories')
      return id && operation === 'cancel' && method === 'POST'
        ? this.cancel(thread, id, await request.json())
        : missing();
    if (!id && method === 'POST') {
      const { answerId } = (await request.json()) as { answerId: string };
      const found = this.live(thread, answerId) ?? this.start(thread, answerId);
      return this.answer(thread, found);
    }
    if (!id && method === 'GET')
      return Response.json({
        meetings: room
          .filter(
            ({ meeting, lines }) =>
              meeting.status === 'DELETED' ||
              (meeting.status === 'SAVED' && lines.length > 0),
          )
          .sort((a, b) =>
            b.meeting.range.lastAt.localeCompare(a.meeting.range.lastAt),
          )
          .map((stored) => this.view(thread, stored)),
      });
    const stored = room.find(({ meeting }) => meeting.id === id);
    if (!stored) return missing();
    if (method === 'GET') {
      this.advance(stored);
      return this.answer(thread, stored);
    }
    if (method === 'POST' && operation === 'lines' && last === 'memory')
      return this.send(
        thread,
        stored,
        lineId,
        (await request.json()) as MeetingMemorySend & { requestId: string },
      );
    if (method === 'POST' && operation === 'draft') {
      if (stored.meeting.status !== 'FAILED') return conflict();
      stored.fails = false;
      stored.step = 0;
      Object.assign(stored.meeting, {
        status: 'DRAFTING',
        progress: { done: 0, total: 0 },
        version: stored.meeting.version + 1,
      });
      return this.answer(thread, stored);
    }
    if (method === 'PUT')
      return this.save(thread, stored, (await request.json()) as MeetingSave);
    if (method === 'DELETE') {
      const version = Number(new URL(request.url).searchParams.get('version'));
      const { meeting } = stored;
      if (meeting.status !== 'SAVED') return conflict();
      if (meeting.savedBy !== ME) return refused(403, 'FORBIDDEN');
      if (meeting.version !== version) return conflict();
      Object.assign(meeting, {
        status: 'DELETED',
        version: version + 1,
        deletedBy: ME,
        deletedAt: now(),
      });
      stored.lines = [];
      return new Response(null, { status: 204 });
    }
    return new Response(null, { status: 405 });
  }

  private room(thread: string): Stored[] {
    const room =
      this.rooms.get(thread) ??
      (thread === NORMAL_THREAD_ID ? [lastMeeting()] : []);
    this.rooms.set(thread, room);
    return room;
  }

  private live(thread: string, answerId: string): Stored | undefined {
    return this.room(thread).find(
      ({ meeting }) =>
        meeting.answerId === answerId && meeting.status !== 'DELETED',
    );
  }

  private start(thread: string, answerId: string): Stored {
    const stored: Stored = {
      meeting: started(answerId, '2026-12-29T01:00:00Z', 23),
      step: 0,
      fails: thread === ERROR_MID_THREAD_ID,
      lines: [],
    };
    this.room(thread).push(stored);
    return stored;
  }

  private advance(stored: Stored) {
    const { meeting } = stored;
    if (meeting.status !== 'DRAFTING') return;
    if (++stored.step === 1) meeting.progress = { done: 1, total: 2 };
    else
      Object.assign(meeting, {
        status: stored.fails ? 'FAILED' : 'DRAFTED',
        progress: null,
        skipped: stored.fails ? 0 : 12,
        version: meeting.version + 1,
      });
  }

  private save(thread: string, stored: Stored, sent: MeetingSave): Response {
    const room = this.room(thread);
    const { meeting } = stored;
    const replacements = sent.replacements ?? [];
    const texts = [...sent.lines, ...replacements].map(cleaned);
    if (texts.length === 0 || texts.includes(null)) return invalid();
    if (
      sent.version !== meeting.version ||
      !['DRAFTED', 'FAILED', 'SAVED'].includes(meeting.status)
    )
      return conflict();
    const [error, commit] =
      meeting.status === 'SAVED'
        ? this.edited(stored, sent, texts as MeetingLineText[])
        : this.kept(thread, stored, sent, texts as MeetingLineText[]);
    if (error) return error;
    commit?.();
    return this.answer(thread, stored);
  }

  /** 초안을 남긴다. 모두 맞을 때만 바꾸도록 할 일을 돌려준다. */
  private kept(
    thread: string,
    stored: Stored,
    sent: MeetingSave,
    texts: MeetingLineText[],
  ): [Response | null, (() => void)?] {
    const room = this.room(thread);
    const { meeting } = stored;
    if (sent.basis === undefined || sent.lines.some(({ id }) => id))
      return [invalid()];
    if (sent.basis !== basisOf(room)) return [conflict()];
    const draft = new Map(
      meeting.status === 'DRAFTED'
        ? this.draft(thread).map((each) => [each.key, each])
        : [],
    );
    const used = new Set<string>();
    const lines: StoredLine[] = [];
    for (const [index, each] of sent.lines.entries()) {
      const from = each.key === undefined ? null : draft.get(each.key);
      if (each.key !== undefined) {
        if (!from || from.saved || used.has(each.key)) return [invalid()];
        used.add(each.key);
      }
      const text = texts[index];
      lines.push({
        id: crypto.randomUUID(),
        text,
        talk: DRAFT.find(({ key }) => key === each.key)?.talk ?? null,
        previous:
          each.linked === false || text.kind === 'TODO'
            ? null
            : (from?.previous?.lineId ?? null),
        date: dayOf(meeting.range.lastAt),
        closed: null,
        memories: [],
      });
    }
    const changes: [Stored, StoredLine, MeetingLineText][] = [];
    for (const [index, each] of (sent.replacements ?? []).entries()) {
      const from = draft.get(each.key);
      const owner = room.find(({ lines }) =>
        lines.some(({ id }) => id === each.lineId),
      );
      const target = owner?.lines.find(({ id }) => id === each.lineId);
      if (
        !owner ||
        !target ||
        from?.saved?.lineId !== each.lineId ||
        used.has(each.key)
      )
        return [invalid()];
      used.add(each.key);
      changes.push([owner, target, texts[sent.lines.length + index]]);
    }
    return [
      null,
      () => {
        for (const [, target, text] of changes) target.text = text;
        for (const owner of new Set(changes.map(([each]) => each)))
          Object.assign(owner.meeting, edit(owner));
        stored.lines = lines;
        Object.assign(meeting, {
          status: 'SAVED',
          skipped: 0,
          version: meeting.version + 1,
          savedBy: ME,
          savedAt: now(),
        });
      },
    ];
  }

  private edited(
    stored: Stored,
    sent: MeetingSave,
    texts: MeetingLineText[],
  ): [Response | null, (() => void)?] {
    if ((sent.replacements ?? []).length > 0 || sent.lines.some((l) => l.key))
      return [invalid()];
    const left = new Map(stored.lines.map((each) => [each.id, each]));
    const lines: StoredLine[] = [];
    for (const [index, each] of sent.lines.entries()) {
      const text = texts[index];
      if (!each.id) {
        lines.push({
          id: crypto.randomUUID(),
          text,
          talk: null,
          previous: null,
          date: dayOf(stored.meeting.range.lastAt),
          closed: null,
          memories: [],
        });
        continue;
      }
      const old = left.get(each.id);
      if (!old) return [conflict()];
      left.delete(each.id);
      const closed =
        each.closed === undefined
          ? old.closed
          : each.closed
            ? (old.closed ?? { by: ME, at: now() })
            : null;
      const cut = each.linked === false || text.kind === 'TODO';
      lines.push({
        ...old,
        text,
        closed,
        previous: cut ? null : old.previous,
      });
    }
    return [
      null,
      () => {
        stored.lines = lines;
        Object.assign(stored.meeting, edit(stored));
      },
    ];
  }

  private memoriesOf(thread: string): StoredMemory[] {
    const memories =
      this.memories.get(thread) ??
      (thread === NORMAL_THREAD_ID ? lastMemories() : []);
    this.memories.set(thread, memories);
    return memories;
  }

  /** 줄에서 보낸 것 가운데 쓰이거나 기다리는 마지막 것. 없으면 마지막에 보낸 것이다. */
  private memoryOf(thread: string, line: StoredLine): MeetingMemory | null {
    const sent = line.memories.flatMap((id) =>
      this.memoriesOf(thread).filter((each) => each.id === id),
    );
    const live = ({ status }: StoredMemory) =>
      status === 'CANDIDATE' || status === 'CONFIRMED';
    const now = sent.filter(live).at(-1) ?? sent.at(-1);
    if (!now) return null;
    const { status, mine, share } = now;
    return {
      id: now.id,
      state:
        status === 'CANDIDATE'
          ? 'WAITING'
          : status === 'CANCELLED'
            ? 'WITHDRAWN'
            : status,
      text: now.text,
      agents: now.agents,
      startsOn: startOf(now.since),
      status,
      share,
      cancellable: mine && live(now),
      replaceable: status === 'CONFIRMED',
      resendable: !live(now),
    };
  }

  /** 가짜 화면의 사람은 관리 권한이 없어, 보낸 것은 모두 승인을 기다린다. */
  private send(
    thread: string,
    stored: Stored,
    lineId: string,
    sent: MeetingMemorySend & { requestId: string },
  ): Response {
    const { fact, agents, replaces, share, keepBoth } = sent;
    const target = stored.lines.find(({ id }) => id === lineId);
    if (!target) return missing();
    if (
      target.text.kind !== 'DECIDED' ||
      agents.length === 0 ||
      (agents.includes('common') && agents.length > 1) ||
      [replaces, share, keepBoth].filter(Boolean).length > 1
    )
      return invalid();
    if (!fact || Array.from(fact).length > 300)
      return refused(400, 'MEMORY_TEXT_INVALID');
    const all = this.memoriesOf(thread);
    const answer = (value: Partial<MeetingMemorySent>) =>
      Response.json({
        line: null,
        similar: [],
        similarityChecked: true,
        ...value,
      });
    const line = () => this.shown(thread, target);
    if (this.done.has(sent.requestId)) return answer({ line: line() });
    const own = this.memoryOf(thread, target);
    if (own && !own.resendable && own.id !== (replaces ?? share))
      return conflict();

    const { since } = target.text;
    const uses = (memory: StoredMemory) =>
      memory.agents.includes('common') ||
      agents.every((mark) => memory.agents.includes(mark));
    const live = all.filter(({ status }) => status === 'CONFIRMED');
    const same = all.filter(
      (each) =>
        each.text === fact &&
        each.id !== replaces &&
        ['CONFIRMED', 'CANDIDATE'].includes(each.status) &&
        uses(each),
    );
    const picked = live.find(({ id }) => id === (replaces ?? share));
    if (share) {
      if (!picked || uses(picked)) return memoryConflict();
      if (
        all.some(
          (each) =>
            each.share &&
            each.status === 'CANDIDATE' &&
            each.text === picked.text,
        )
      )
        return refused(409, 'MEMORY_SHARE_WAITING');
    } else if (replaces || keepBoth) {
      if (
        (replaces && !picked) ||
        same.length > 0 ||
        (picked?.text === fact && startOf(picked.since) === startOf(since))
      )
        return memoryConflict();
    } else {
      const similar = [
        ...new Set([
          ...same,
          ...live.filter(
            ({ text }) =>
              text === fact ||
              ALIKE.some((word) => text.includes(word) && fact.includes(word)),
          ),
        ]),
      ];
      if (similar.length > 0)
        return answer({
          similar: similar.map((each) => ({
            id: each.id,
            text: each.text,
            savedOn: each.savedOn,
            startsOn: startOf(each.since),
            agents: each.agents,
            together: together(...each.agents, ...agents),
            waiting: each.status === 'CANDIDATE',
          })),
        });
    }
    const id = crypto.randomUUID();
    all.push({
      id,
      text: share && picked ? picked.text : fact,
      agents:
        share && picked
          ? agents.filter((mark) => !picked.agents.includes(mark))
          : agents,
      since,
      status: 'CANDIDATE',
      mine: true,
      share: share !== null,
      savedOn: dayOf(now()),
    });
    target.memories.push(id);
    this.done.add(sent.requestId);
    return answer({ line: line() });
  }

  private cancel(
    thread: string,
    id: string,
    { requestId, expectedStatus }: Record<string, string>,
  ): Response {
    const found = this.memoriesOf(thread).find((each) => each.id === id);
    if (!found) return missing();
    if (!this.done.has(requestId)) {
      if (!found.mine) return refused(403, 'FORBIDDEN');
      if (
        found.status !== expectedStatus ||
        !['CANDIDATE', 'CONFIRMED'].includes(found.status)
      )
        return memoryConflict();
      found.status = 'CANCELLED';
      this.done.add(requestId);
    }
    return new Response(null, { status: 204 });
  }

  private refTo(thread: string, line: StoredLine): MeetingLineRef {
    const owner = this.room(thread).find(({ lines }) => lines.includes(line));
    return {
      lineId: line.id,
      meetingId: owner?.meeting.id ?? '',
      date: line.date,
      ...line.text,
      memory: this.memoryOf(thread, line),
    };
  }

  private shown(thread: string, line: StoredLine): MeetingLine {
    return {
      ...shown(line, linesOf(this.room(thread))),
      memory: this.memoryOf(thread, line),
    };
  }

  private answer = (thread: string, stored: Stored) =>
    Response.json(this.view(thread, stored));

  private view(thread: string, { meeting, lines }: Stored): Meeting {
    const room = this.room(thread);
    return {
      ...meeting,
      basis: basisOf(room),
      memorySavable: true,
      deletable: meeting.status === 'SAVED' && meeting.savedBy === ME,
      draft: meeting.status === 'DRAFTED' ? this.draft(thread) : [],
      lines: lines.map((each) => this.shown(thread, each)),
    };
  }

  /** 초안을 지금 남아 있는 줄과 견준다. */
  private draft(thread: string): MeetingDraftLine[] {
    const all = linesOf(this.room(thread));
    const by = (talk?: string) =>
      talk === undefined ? undefined : all.find((each) => each.talk === talk);
    return DRAFT.map(({ talk, before, near, key, ...text }) => {
      const saved = by(talk);
      const past = saved ? undefined : by(before);
      const close = saved || past ? undefined : by(near);
      return {
        key,
        ...text,
        match: saved ? 'SAME' : 'NEW',
        changed:
          saved !== undefined &&
          (['text', 'since', 'owner', 'due'] as const).some(
            (field) => saved.text[field] !== text[field],
          ),
        saved: saved ? this.refTo(thread, saved) : null,
        previous:
          past && past.text.kind !== 'TODO'
            ? {
                ...this.refTo(thread, past),
                relation: relationOf(past.text.kind, text.kind),
                overlap: false,
              }
            : null,
        near: close ? this.refTo(thread, close) : null,
      };
    });
  }
}

const linesOf = (room: Stored[]) => room.flatMap(({ lines }) => lines);
/** 이 방의 기록이 바뀔 때마다 는다. */
const basisOf = (room: Stored[]) =>
  room
    .filter(({ meeting }) => ['SAVED', 'DELETED'].includes(meeting.status))
    .reduce((sum, { meeting }) => sum + meeting.version, 0);
const edit = ({ meeting }: Stored) => ({
  version: meeting.version + 1,
  updatedBy: ME,
  updatedAt: now(),
});

function relationOf(
  past: MeetingLineKind,
  kind: MeetingLineKind,
): MeetingRelation {
  if (past === 'OPEN') return kind === 'DECIDED' ? 'SETTLED' : 'CONTINUED';
  return kind === 'DECIDED' ? 'CHANGED' : 'REOPENED';
}

function shown(
  stored: StoredLine,
  all: StoredLine[],
): Omit<MeetingLine, 'memory'> {
  const { id, date, text, talk, closed } = stored;
  const past = all.find((each) => each.id === stored.previous);
  const next = all.find((each) => each.previous === id);
  return {
    id,
    ...text,
    date,
    written: talk === null,
    current:
      closed === null &&
      !(next && (text.kind === 'OPEN' || next.text.kind === 'DECIDED')),
    previous: past
      ? {
          lineId: past.id,
          date: past.date,
          topic: past.text.topic,
          kind: past.text.kind,
          relation: relationOf(past.text.kind, text.kind),
          overlap: false,
        }
      : null,
    later: next
      ? {
          lineId: next.id,
          date: next.date,
          relation: relationOf(text.kind, next.text.kind),
          overlap: false,
        }
      : null,
    closed,
  };
}

/** 실 서버와 같이 다듬는다. 받을 수 없으면 null이다. */
function cleaned(sent: MeetingSaveLine): MeetingLineText | null {
  const { kind, agents, rejected } = sent;
  const texts: [string | null, number, boolean][] = [
    [sent.topic, 60, true],
    [sent.text, 300, true],
    [sent.reason, 300, false],
    [sent.owner, 60, false],
    ...rejected.flatMap(
      ({ text, reason }): [string | null, number, boolean][] => [
        [text, 300, true],
        [reason, 300, false],
      ],
    ),
  ];
  if (
    !Array.isArray(agents) ||
    agents.some((agent) => !AGENTS.includes(agent)) ||
    rejected.length > 10 ||
    texts.some(
      ([text, limit, required]) =>
        (required && !text) || Array.from(text ?? '').length > limit,
    )
  )
    return null;
  return line(
    sent.topic,
    kind,
    sent.text,
    AGENTS.filter((agent) => agents.includes(agent)),
    {
      reason: sent.reason || null,
      rejected: rejected.map(({ text, reason }) => ({
        text,
        reason: reason || null,
      })),
      since: kind === 'DECIDED' ? sent.since || null : null,
      owner: kind === 'TODO' ? sent.owner || null : null,
      due: kind === 'TODO' ? sent.due || null : null,
    },
  );
}

const globalMock = globalThis as typeof globalThis & {
  meetingsMock?: MeetingsMock;
};
export function sharedMeetingsMock() {
  if (!globalMock.meetingsMock) globalMock.meetingsMock = new MeetingsMock();
  return globalMock.meetingsMock;
}
