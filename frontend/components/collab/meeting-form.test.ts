/********************************************************
 파일명 : meeting-form.test.ts (components/collab)
 설 명 : 회의 기록 폼(이슈 #620)의 규칙 — 안건의 전문가, 보내는 모양, 그사이 바뀐 기록 위에 내 글을 얹거나 따로 두는 것을 본다.
 *********************************************************/

import { describe, expect, it } from 'vitest';

import type { Meeting } from '@/lib/api/meetings';
import {
  EMPTY_FORM,
  type FormLine,
  type MeetingForm,
  draftForm,
  expertsOf,
  isChanged,
  isSaved,
  keptLines,
  newTopic,
  placeOf,
  placed,
  problemOf,
  replacementOf,
  saveOf,
  savedForm,
  unchosen,
  writtenLine,
} from './meeting-form';
import {
  draftLine,
  meeting,
  savedLine,
  savedMeeting,
  savedRef,
  words,
} from './meeting-test-data';

/** id가 같은 줄을 고친다. */
const edit = (
  form: MeetingForm,
  id: string,
  change: Partial<FormLine>,
): MeetingForm => ({
  ...form,
  topics: form.topics.map((topic) => ({
    ...topic,
    lines: topic.lines.map((line) =>
      line.id === id ? { ...line, ...change } : line,
    ),
  })),
});
const drafted = (now: Meeting) => draftForm(now, EMPTY_FORM);
const texts = (form: MeetingForm) =>
  form.topics.flatMap(({ lines }) => lines.map(({ text }) => text));
const written = (text: string, topic = '회식') =>
  newTopic(topic, [], [{ ...writtenLine(), text }]);

describe('안건의 전문가', () => {
  it('할 일은 안건의 전문가를 따르고 따로 고르지 않아도 남길 수 있다', () => {
    const now = meeting({
      draft: [
        draftLine('d1', { kind: 'TODO', text: '견적 받기', agents: null }),
        draftLine('d2', { agents: ['fin', 'law'] }),
      ],
    });
    const form = drafted(now);
    expect(form.topics).toHaveLength(1);
    expect(problemOf(now, form)).toBeNull();
    expect(saveOf(now, form).lines.map(({ agents }) => agents)).toEqual([
      ['fin', 'law'],
      ['fin', 'law'],
    ]);
  });

  it('할 일뿐인 안건은 골라야 남길 수 있다', () => {
    const now = meeting({
      draft: [draftLine('d1', { kind: 'TODO', agents: null })],
    });
    expect(unchosen(drafted(now))).toBe(1);
  });

  it('정한 줄 하나만 비어 있으면 그 줄을 펴서 알린다', () => {
    const now = meeting({
      draft: [draftLine('d1'), draftLine('d2', { agents: null })],
    });
    const form = drafted(now);
    expect(form.topics[0].lines.map(({ open }) => open)).toEqual([false, true]);
    expect(problemOf(now, form)).toEqual({
      message: '맡을 전문가를 골라 주세요. 1개 남았어요.',
      at: 'd2:experts',
      line: 'd2',
    });
  });

  it('뺀 줄의 전문가는 고르지 않아도 된다', () => {
    const now = meeting({
      draft: [
        draftLine('d1', { topic: '회식', agents: null }),
        draftLine('d2'),
      ],
    });
    expect(unchosen(edit(drafted(now), 'd1', { removed: true }))).toBe(0);
  });
});

describe('보내는 모양', () => {
  it('정한 것만 언제부터를, 할 일만 담당과 기한을 보내고 빈칸을 다듬는다', () => {
    const now = meeting({ draft: [draftLine('d1'), draftLine('d2')] });
    const filled = {
      since: '2027-01-01',
      owner: ' 이도윤  과장 ',
      due: '2027-01-08',
    };
    const form = edit(
      edit(drafted(now), 'd1', {
        ...filled,
        text: ' 3,000만\n원 ',
        reason: ' ',
        rejected: [
          { text: '', reason: ' ' },
          { text: '5,000만 원', reason: '' },
        ],
      }),
      'd2',
      { ...filled, kind: 'TODO' },
    );
    expect(saveOf(now, form)).toEqual({
      version: 1,
      basis: 4,
      replacements: [],
      lines: [
        {
          key: 'd1',
          linked: true,
          topic: '승인 기준',
          kind: 'DECIDED',
          text: '3,000만 원',
          reason: null,
          rejected: [{ text: '5,000만 원', reason: null }],
          since: '2027-01-01',
          owner: null,
          due: null,
          agents: ['fin'],
        },
        expect.objectContaining({
          since: null,
          owner: '이도윤 과장',
          due: '2027-01-08',
        }),
      ],
    });
  });

  it('남긴 기록이면 줄의 id를 보내고 닫음은 건드리지 않는다', () => {
    const now = savedMeeting([savedLine('l1')]);
    const sent = saveOf(now, savedForm(now));
    expect(sent).not.toHaveProperty('basis');
    expect(sent.lines[0]).toMatchObject({ id: 'l1', linked: true });
    expect(sent.lines[0]).not.toHaveProperty('closed');
  });

  it('남길 수 없는 까닭을 먼저 채울 칸과 함께 알린다', () => {
    const now = meeting({ draft: [draftLine('d1')] });
    const form = drafted(now);
    const why = (change: Partial<FormLine>) =>
      problemOf(now, edit(form, 'd1', change));
    expect(why({ text: ' ' })).toMatchObject({ at: 'd1:text', line: 'd1' });
    expect(why({ text: '가'.repeat(301) })?.at).toBe('d1:text');
    expect(why({ reason: '가'.repeat(301) })?.at).toBe('d1:reason');
    expect(why({ rejected: [{ text: '', reason: '비쌈' }] })?.message).toBe(
      '고르지 않은 안을 적거나 그 안을 빼 주세요.',
    );
    expect(why({ kind: 'TODO', owner: '가'.repeat(61) })?.at).toBe('d1:owner');
    expect(why({ removed: true })?.message).toContain('남길 것이 없어요');
    const [topic] = form.topics;
    expect(
      problemOf(now, { ...form, topics: [{ ...topic, topic: ' ' }] }),
    ).toMatchObject({ at: `${topic.id}:topic` });
  });

  it('줄이 100개를 넘어도 막지 않는다', () => {
    const now = meeting({
      draft: Array.from({ length: 101 }, (_, index) => draftLine(`d${index}`)),
    });
    expect(problemOf(now, drafted(now))).toBeNull();
  });
});

describe('바꿨는지와 남았는지', () => {
  it('같은 이름의 안건이 떨어져 있어 묶여도 고친 것으로 보지 않는다', () => {
    const now = savedMeeting([
      savedLine('l1'),
      savedLine('l2', { topic: '회식', agents: [] }),
      savedLine('l3', { agents: ['law', 'fin'] }),
    ]);
    const form = savedForm(now);
    expect(isChanged(now, form)).toBe(false);
    expect(isChanged(now, edit(form, 'l3', { reason: '까닭' }))).toBe(true);
    expect(isChanged(now, edit(form, 'l3', { own: undefined }))).toBe(true);
    expect(isChanged(now, edit(form, 'l1', { removed: true }))).toBe(true);
    // 이어진 것이 없으면 끊을 것도 없다.
    expect(isChanged(now, edit(form, 'l1', { linked: false }))).toBe(false);
  });

  it('보낸 것이 순서까지 그대로 남아 있을 때만 내 것이 남은 것으로 본다', () => {
    const now = meeting({ draft: [draftLine('d1'), draftLine('d2')] });
    const sent = saveOf(
      now,
      edit(drafted(now), 'd2', { text: ' 고친  글', own: ['law', 'fin'] }),
    );
    const kept = [
      savedLine('l1'),
      savedLine('l2', { text: '고친 글', agents: ['fin', 'law'] }),
    ];
    expect(isSaved(sent, savedMeeting(kept))).toBe(true);
    expect(isSaved(sent, savedMeeting([...kept].reverse()))).toBe(false);
    expect(isSaved(sent, savedMeeting(kept, { version: 3 }))).toBe(false);
    expect(
      isSaved(sent, savedMeeting([kept[0], { ...kept[1], reason: '까닭' }])),
    ).toBe(false);
  });
});

describe('초안을 다시 읽었을 때', () => {
  const before = meeting({
    draft: [
      draftLine('d1', {
        previous: { ...savedRef(), relation: 'CHANGED', overlap: false },
      }),
      draftLine('d2', { topic: '회식', text: '금요일' }),
    ],
  });

  it('고친 글과 뺀 줄, 직접 쓴 줄을 두고, 이미 남긴 것이 된 줄만 따로 둔다', () => {
    const form = {
      ...edit(edit(drafted(before), 'd1', { text: '내 글' }), 'd2', {
        text: '목요일',
      }),
    };
    form.topics = [...form.topics, written('직접 쓴 글', '점검')];
    const now = meeting({
      basis: 5,
      draft: [
        before.draft[0],
        draftLine('d2', {
          topic: '회식',
          text: '금요일',
          match: 'SAME',
          saved: savedRef({ topic: '회식', text: '금요일' }),
        }),
        draftLine('d3', { text: '새 줄' }),
      ],
    });
    const next = draftForm(now, form);
    expect(texts(next)).toEqual(['내 글', '새 줄', '직접 쓴 글']);
    const kept = keptLines(form, now);
    expect(kept.map(({ line }) => line.text)).toEqual(['목요일']);
    expect(placeOf(kept[0], now)).toBe('d2');
    expect(saveOf(now, next).lines.map(({ key }) => key)).toEqual([
      'd1',
      'd3',
      undefined,
    ]);
  });

  it('초안에서 없어진 줄에 쓰던 글은 따로 두고, 줄로 더할 수 있다', () => {
    const form = edit(drafted(before), 'd1', { text: '내가 고친 글' });
    const now = meeting({ basis: 5, draft: [draftLine('d2')] });
    const [kept] = keptLines(form, now);
    expect(kept.line.text).toBe('내가 고친 글');
    expect(placeOf(kept, now)).toBeNull();
    const next = placed(draftForm(now, form), now, kept);
    expect(texts(next)).toContain('내가 고친 글');
  });

  it('지난 줄이 달라지면 이어짐을 다시 켜고, 그대로면 끊은 것을 지킨다', () => {
    const form = edit(drafted(before), 'd1', { linked: false });
    expect(draftForm(before, form).topics[0].lines[0].linked).toBe(false);
    const now = meeting({
      draft: [
        draftLine('d1', {
          previous: {
            ...savedRef({ lineId: 'past-2' }),
            relation: 'CHANGED',
            overlap: false,
          },
        }),
      ],
    });
    expect(draftForm(now, form).topics[0].lines[0].linked).toBe(true);
  });
});

describe('이미 남긴 줄 바꾸기', () => {
  const saved = savedRef({
    text: '2,000만 원',
    reason: '남긴 이유',
    rejected: [{ text: '남긴 안', reason: null }],
    topic: '사람이 고친 이름',
    agents: ['law'],
  });
  const line = draftLine('d1', {
    match: 'SAME',
    changed: true,
    saved,
    text: '3,000만 원',
  });
  const now = meeting({ draft: [line] });
  const pick = (mine: MeetingForm['replaced'][string]['mine'] = null) => ({
    ...EMPTY_FORM,
    replaced: { d1: { saved, mine } },
  });
  const mine = {
    topic: line.topic,
    line: {
      ...drafted(meeting({ draft: [draftLine('d1', { text: '3,000만 원' })] }))
        .topics[0].lines[0],
      reason: '내가 쓴 이유',
    },
  };

  it('새 초안에 이유가 없으면 남긴 이유와 안, 이름, 전문가를 지킨다', () => {
    expect(replacementOf(line, null)).toMatchObject({
      topic: '사람이 고친 이름',
      text: '3,000만 원',
      reason: '남긴 이유',
      rejected: [{ text: '남긴 안', reason: null }],
      agents: ['law'],
    });
    expect(replacementOf({ ...line, reason: '새 이유' }, null).reason).toBe(
      '새 이유',
    );
  });

  it('내가 쓰던 글은 고친 칸만 얹어 바꾸기로 보낸다', () => {
    const form = placed(drafted(now), now, mine);
    expect(saveOf(now, form)).toMatchObject({
      lines: [],
      replacements: [
        {
          key: 'd1',
          lineId: 'past-1',
          topic: '사람이 고친 이름',
          reason: '내가 쓴 이유',
          rejected: [{ text: '남긴 안', reason: null }],
          agents: ['law'],
        },
      ],
    });
  });

  it('바꾸려던 줄을 남이 고치면 고른 것을 풀고 내 글은 따로 둔다', () => {
    const changed = meeting({
      draft: [{ ...line, saved: { ...saved, reason: '남이 고친 이유' } }],
    });
    const next = draftForm(changed, pick(mine));
    expect(next.replaced).toEqual({});
    expect(next.unpicked).toEqual(['d1']);
    expect(keptLines(pick(mine), changed)).toEqual([mine]);
    // 그대로면 고른 것이 살아 있고 따로 둘 것이 없다.
    expect(draftForm(now, pick(mine)).replaced.d1.mine).toBe(mine);
    expect(keptLines(pick(mine), now)).toEqual([]);
  });

  it('바꾸기로 옮긴 글도 두 번째 겹침에서 남는다', () => {
    const taken = savedMeeting([savedLine('l1', { text: '딴 줄' })]);
    expect(keptLines(pick(mine), taken)).toEqual([mine]);
    // 바꾸려던 줄이 지워져 새 줄이 되면 내 글이 그 줄의 내용이 된다.
    const freed = meeting({ draft: [draftLine('d1', { text: '3,000만 원' })] });
    const next = draftForm(freed, pick(mine));
    expect(next.topics[0].lines[0]).toMatchObject({
      id: 'd1',
      reason: '내가 쓴 이유',
    });
    // 초안의 글로 바꾸기만 골랐으면 따로 둘 내 글이 없다.
    expect(keptLines(pick(), taken)).toEqual([]);
  });
});

describe('남이 남긴 기록과 내가 쓰던 글', () => {
  const before = meeting({
    draft: [
      draftLine('d1', { text: '하나' }),
      draftLine('d2', { text: '둘' }),
      draftLine('d3', { text: '셋' }),
    ],
  });
  const now = savedMeeting([
    savedLine('l1', { text: '하나' }),
    savedLine('l2', { text: '둘', agents: ['law'] }),
  ]);

  it('이유만 고친 줄도 겹침 뒤에 남고, 고치지 않은 줄은 두지 않는다', () => {
    const form = edit(drafted(before), 'd1', { reason: '내가 쓴 이유' });
    const kept = keptLines(form, now);
    expect(kept.map(({ line }) => line.id)).toEqual(['d1']);
    expect(placeOf(kept[0], now)).toBe('l1');
    // 지금 기록에 이미 같은 글이 있으면 둘 까닭이 없다.
    expect(
      keptLines(
        form,
        savedMeeting([
          savedLine('l1', { text: '하나', reason: '내가 쓴 이유' }),
        ]),
      ),
    ).toEqual([]);
  });

  it('잇지 않기가 남지 않았거나 바꾸기를 함께 보냈으면 남은 것으로 보지 않는다', () => {
    const previous = {
      ...savedRef(),
      relation: 'CHANGED' as const,
      overlap: false,
    };
    const linked = savedMeeting([savedLine('l1', { previous })]);
    const cut = edit(savedForm(linked), 'l1', { linked: false });
    const sent = saveOf(linked, cut);
    // 다른 사람이 안건을 닫기만 해도 version은 하나 늘고 글은 같다.
    expect(isSaved(sent, { ...linked, version: 3 })).toBe(false);
    const saved = savedMeeting([savedLine('l1')], { version: 3 });
    expect(isSaved(sent, saved)).toBe(true);

    const draft = meeting({ draft: [draftLine('d1')] });
    const both = {
      ...saveOf(draft, drafted(draft)),
      replacements: [{ key: 'd2', lineId: 'past-1', ...words() }],
    };
    expect(isSaved(both, savedMeeting([savedLine('l1')]))).toBe(false);
  });

  it('같은 글의 할 일이 둘이었는데 내 줄이 빠졌으면 다른 사람의 할 일에 덮지 않는다', () => {
    const todo = { kind: 'TODO' as const, text: '견적 받기' };
    const twins = meeting({
      draft: [
        draftLine('d1', { ...todo, owner: '이도윤' }),
        draftLine('d2', { ...todo, owner: '박지훈' }),
        draftLine('d3', { ...todo, owner: '박지훈', topic: 'ERP' }),
      ],
    });
    const left = savedMeeting([
      savedLine('l2', { ...todo, owner: '박지훈' }),
      savedLine('l3', { ...todo, owner: '박지훈', topic: 'ERP' }),
    ]);
    const keptOf = (id: string) =>
      keptLines(edit(drafted(twins), id, { due: '2027-01-08' }), left)[0];
    expect(placeOf(keptOf('d1'), left)).toBeNull();
    expect(placeOf(keptOf('d2'), left)).toBe('l2');
    expect(placeOf(keptOf('d3'), left)).toBe('l3');
  });

  it('내가 고치지 않은 칸과 안건 이름은 남이 고친 것을 둔다', () => {
    const mine = savedMeeting([savedLine('l1', { since: '2027-01-01' })]);
    const theirs = savedMeeting(
      [
        savedLine('l1', {
          topic: '바뀐 이름',
          since: '2027-03-01',
          reason: '남이 쓴 이유',
        }),
      ],
      { version: 3 },
    );
    const form = edit(savedForm(mine), 'l1', { text: '오타를 고친 글' });
    const [kept] = keptLines(form, theirs);
    const next = placed(savedForm(theirs), theirs, kept);
    expect(saveOf(theirs, next).lines).toMatchObject([
      {
        id: 'l1',
        topic: '바뀐 이름',
        text: '오타를 고친 글',
        since: '2027-03-01',
        reason: '남이 쓴 이유',
      },
    ]);
  });

  it('내가 고친 칸을 그 줄에 넣고 전문가와 id는 지금 줄의 것을 둔다', () => {
    const form = edit(drafted(before), 'd2', {
      reason: '내 이유',
      since: '2027-03-01',
    });
    const [kept] = keptLines(form, now);
    const sent = saveOf(now, placed(savedForm(now), now, kept));
    expect(sent.lines).toHaveLength(2);
    expect(sent.lines[1]).toMatchObject({
      id: 'l2',
      reason: '내 이유',
      since: '2027-03-01',
      agents: ['law'],
    });
  });

  it('안건 이름이 다르면 그 줄만 옮기고, 옆줄의 이름과 옮긴 줄의 전문가는 그대로다', () => {
    const form = drafted(before);
    const renamed = {
      ...form,
      topics: [{ ...form.topics[0], topic: '바꾼 이름' }],
    };
    const kept = keptLines(renamed, now).find(({ line }) => line.id === 'd1');
    if (!kept) throw new Error('쓰던 글이 없다');
    const next = placed(savedForm(now), now, kept);
    expect(
      saveOf(now, next).lines.map(({ id, topic, agents }) => [
        id,
        topic,
        agents,
      ]),
    ).toEqual([
      ['l2', '승인 기준', ['law']],
      ['l1', '바꾼 이름', ['fin']],
    ]);
  });

  it('짝이 없거나 둘이면 그때의 전문가를 지닌 새 줄로 더한다', () => {
    const form = edit(drafted(before), 'd3', { text: '셋 고침', own: ['law'] });
    const [kept] = keptLines(form, now);
    expect(placeOf(kept, now)).toBeNull();
    const next = placed(savedForm(now), now, kept);
    const added = saveOf(now, next).lines[2];
    expect(added).toMatchObject({ text: '셋 고침', agents: ['law'] });
    expect(added).not.toHaveProperty('id');

    const [one] = keptLines(edit(drafted(before), 'd1', { reason: '왜' }), now);
    const twins = savedMeeting([
      savedLine('l1', { text: '하나' }),
      savedLine('l9', { text: '하나' }),
    ]);
    expect(placeOf(one, twins)).toBeNull();
  });

  it('다른 안건에 묶인 줄을 새 안건으로 옮겨도 따르던 전문가가 바뀌지 않는다', () => {
    const topic = newTopic('회식', ['sol'], [{ ...writtenLine(), text: '글' }]);
    const [kept] = keptLines({ ...EMPTY_FORM, topics: [topic] }, now);
    const next = placed(savedForm(now), now, kept);
    const last = next.topics[next.topics.length - 1];
    expect(expertsOf(last, last.lines[0])).toEqual(['sol']);
  });
});
