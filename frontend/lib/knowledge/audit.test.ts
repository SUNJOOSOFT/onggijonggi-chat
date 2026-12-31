/********************************************************
 파일명 : audit.test.ts (lib/knowledge)
 설 명 : 지식 감사 화면(이슈 #546)이 기록의 값을 사람 말로 바꾸는 규칙 — 조직 · 전문가 · 등급의 이름, 모르는 값을 그대로 보이는 것.
 *********************************************************/

import { describe, expect, it } from 'vitest';

import type { AuditOptions } from '@/lib/api/knowledge-audit';
import {
  actionLabel,
  actorLabel,
  changedFields,
  nodeLabel,
  revertRefusal,
  revertedFields,
  targetLabel,
} from './audit';

const options: AuditOptions = {
  nodes: [
    { id: 'top', parentId: null, name: '경영본부', active: true },
    { id: 'fin', parentId: 'top', name: '재무팀', active: false },
  ],
  people: [],
  gradeNames: { NORMAL: '공개', INTERNAL: '사내', SECRET: '비밀' },
};

describe('바뀐 칸', () => {
  it('조직과 전문가와 등급을 이름으로 보이고, 같은 칸은 뺀다', () => {
    expect(
      changedFields(
        {
          before: {
            nodeId: 'top',
            agents: ['common', 'fin'],
            grade: 'PENDING',
            version: 1,
            agent: 'fin',
          },
          after: {
            nodeId: 'fin',
            agents: ['law'],
            grade: 'SECRET',
            version: 2,
            agent: 'fin',
          },
        },
        options,
      ),
    ).toEqual([
      { field: '조직', label: '경영본부 → 경영본부 › 재무팀(비활성)' },
      { field: '전문가 표시', label: '공통 · FIN → LAW' },
      { field: '등급', label: '판정 전 → 비밀' },
      { field: '버전', label: 'v1 → v2' },
    ]);
  });

  it('되돌린 기록은 번호로 보이고, 되돌리면 바뀔 것은 거꾸로 보인다', () => {
    const change = {
      before: { version: 2, label: '이름' },
      after: { version: 3, label: '새 이름', restoredFrom: 1, revertedSeq: 7 },
    };
    expect(changedFields(change, options)).toContainEqual({
      field: '되돌린 기록',
      label: '7번',
    });
    expect(revertedFields(change, options)).toEqual([
      { field: '버전', label: 'v3 → v2' },
      { field: '보이는 이름', label: '새 이름 → 이름' },
    ]);
  });

  it('지침의 제품 기본판은 되돌아가지 않으므로 되돌릴 것에 넣지 않는다', () => {
    expect(
      revertedFields(
        {
          before: { version: 1, baseVersion: 'aaaaaaaaaa' },
          after: { version: 2, baseVersion: 'bbbbbbbbbb' },
        },
        options,
      ),
    ).toEqual([{ field: '버전', label: 'v2 → v1' }]);
  });

  it('모르는 칸과 값은 이름과 값을 그대로 보인다', () => {
    expect(
      changedFields(
        {
          before: null,
          after: {
            until: '2027-01-01',
            grade: 'TOP',
            agents: 'fin',
            extra: { a: [1] },
            toString: 3,
          },
        },
        options,
      ),
    ).toEqual([
      { field: 'until', label: '2027-01-01' },
      { field: '등급', label: 'TOP' },
      { field: '전문가 표시', label: 'fin' },
      { field: 'extra', label: '{"a":[1]}' },
      { field: 'toString', label: '3' },
    ]);
  });

  it('서류철의 등급은 고른 등급과 최종 등급을 이름으로 보인다', () => {
    const of = 'KNOWLEDGE_DOCUMENT';
    expect(
      changedFields(
        {
          before: { of, grade: 'PENDING', picked: 'NORMAL' },
          after: { of, grade: 'SECRET', picked: 'SECRET' },
        },
        options,
      ),
    ).toEqual([
      { field: '등급', label: '판정 전 → 비밀' },
      { field: '고른 등급', label: '공개 → 비밀' },
    ]);
  });

  it('스킬의 등급과 초안의 상태를 사람 말로 보인다', () => {
    expect(
      changedFields(
        {
          before: null,
          after: { of: 'KNOWLEDGE_SKILL', grade: 'SECRET', status: 'DRAFT' },
        },
        options,
      ),
    ).toEqual([
      { field: '대상', label: '스킬' },
      { field: '등급', label: '비밀' },
      { field: '상태', label: '초안' },
    ]);
  });

  it('스킬과 기억의 상태를 사람 말로 보인다', () => {
    expect(
      changedFields(
        { before: { status: 'ACTIVE' }, after: { status: 'DISABLED' } },
        options,
      ),
    ).toEqual([{ field: '상태', label: '사용 중 → 사용 안 함' }]);
    expect(
      changedFields(
        {
          before: { status: 'CANDIDATE' },
          after: { status: 'REJECTED', reasonHash: 'ab12' },
        },
        options,
      ),
    ).toEqual([{ field: '상태', label: '승인 대기 → 반려됨' }]);
  });

  it('기억의 이의 요청과 삭제는 식별자와 해시 없이 보인다', () => {
    const objectionId = '0b9f7c1e-0000-4000-8000-000000000001';
    const shown = (
      before: Record<string, unknown> | null,
      after: Record<string, unknown>,
    ) => changedFields({ before, after }, options);
    expect(
      shown(null, { objectionId, objection: 'OPEN', proposed: true }),
    ).toEqual([{ field: '제안한 문장', label: '있음' }]);
    expect(
      shown(
        { objectionId, objection: 'OPEN' },
        { objectionId, objection: 'REJECTED', reasonHash: 'ab12' },
      ),
    ).toEqual([]);
    expect(
      shown({ status: 'CONFIRMED' }, { status: 'CANCELLED', purged: true }),
    ).toEqual([
      { field: '상태', label: '확정 → 취소됨' },
      { field: '기억의 글', label: '완전히 지움' },
    ]);
    expect(
      shown(
        { status: 'CANDIDATE' },
        { status: 'CONFIRMED', withoutReplacing: true },
      ),
    ).toEqual([
      { field: '상태', label: '승인 대기 → 확정' },
      { field: '이전 기억', label: '대체하지 않음' },
    ]);
  });

  it('함께 쓰기의 승인은 어느 기억과 함께 쓰는지 보이고, 그 기억에는 전문가만 보인다', () => {
    expect(
      changedFields(
        {
          before: { status: 'CANDIDATE' },
          after: { status: 'REPLACED', sharedWith: '12345678-aaaa' },
        },
        options,
      ),
    ).toEqual([
      { field: '상태', label: '승인 대기 → 함께 쓰기로 함' },
      { field: '함께 쓰는 기억', label: '12345678' },
    ]);
    const shared = { replaces: '12345678-aaaa', sharedWith: '12345678-aaaa' };
    expect(changedFields({ before: null, after: shared }, options)).toEqual([
      { field: '함께 쓰는 기억', label: '12345678' },
    ]);
    expect(
      changedFields(
        {
          before: { agents: ['fin'] },
          after: { agents: ['fin', 'law'], sharedFrom: '12345678-aaaa' },
        },
        options,
      ),
    ).toEqual([{ field: '전문가 표시', label: 'FIN → FIN · LAW' }]);
  });

  it('회의 기록에서 보낸 기억이면 그렇게 보이고, 줄의 id는 보이지 않는다', () => {
    expect(
      changedFields(
        { before: null, after: { meeting: true, lineId: '12345678-aaaa' } },
        options,
      ),
    ).toEqual([{ field: '어디서', label: '회의 기록에서' }]);
  });

  it('역할 설명을 비우면 기본 설명으로 보인다', () => {
    expect(
      changedFields(
        { before: { role: '자금 검토' }, after: { role: null } },
        options,
      ),
    ).toEqual([{ field: '역할 설명', label: '자금 검토 → 기본 설명' }]);
  });
});

it('무엇을 누가 어떻게 바꿨는지 보인다', () => {
  expect(targetLabel({ kind: 'INSTRUCTION', title: 'fin' })).toBe('FIN 지침');
  expect(targetLabel({ kind: 'INSTRUCTION', title: 'hr' })).toBe('hr 지침');
  expect(targetLabel({ kind: 'FOLDER', title: '예산' })).toBe('서류철 "예산"');
  expect(targetLabel({ kind: 'GRADE', title: null })).toBe('방 문서의 등급');
  expect(targetLabel({ kind: 'GRADE', title: '예산', gradeOf: 'FOLDER' })).toBe(
    '서류철 "예산"의 등급',
  );
  expect(
    targetLabel({ kind: 'GRADE', title: '주간 보고', gradeOf: 'SKILL' }),
  ).toBe('스킬 "주간 보고"의 등급');
  expect(targetLabel({ kind: 'SKILL', title: '주간 보고' })).toBe(
    '스킬 "주간 보고"',
  );
  expect(targetLabel({ kind: 'MEMORY', title: null })).toBe('기억');
  expect(targetLabel({ kind: 'NEW_KIND', title: null })).toBe('NEW_KIND');

  const label = (kind: string, action: string) =>
    actionLabel({ kind, action, after: { reviewedSeq: 7 } });
  expect(label('FOLDER', 'REVIEWED')).toBe('확인함(기록 7번)');
  expect(label('INSTRUCTION', 'RESTORED')).toBe('이전 버전으로 되돌림');
  expect(label('SKILL', 'DRAFTED')).toBe('초안을 만듦');
  expect(label('SKILL', 'APPROVED')).toBe('초안을 승인함');
  expect(label('SKILL', 'REJECTED')).toBe('초안을 반려함');
  expect(label('MEMORY', 'RESTORED')).toBe('다시 확정');
  expect(label('MEMORY', 'REJECTED')).toBe('저장 요청을 반려함');
  expect(label('MEMORY', 'OBJECTED')).toBe('이의 요청이 들어옴');
  expect(label('MEMORY', 'OBJECTION_ACCEPTED')).toBe('이의 요청을 받아들임');
  expect(label('MEMORY', 'OBJECTION_REJECTED')).toBe(
    '이의 요청을 받아들이지 않음',
  );
  expect(revertRefusal('SUCCEEDED')).toContain('다른 기억이 쓰이고 있어');
  expect(revertRefusal('NODE_CLOSED')).toContain('비활성');
  expect(label('MEMORY', 'NEW_ACTION')).toBe('NEW_ACTION');

  expect(actorLabel({ actorName: null, source: 'ETL' })).toBe(
    '시스템(문서 처리)',
  );
  expect(actorLabel({ actorName: null, source: null })).toBe(
    '이름을 알 수 없는 사람',
  );
  expect(nodeLabel(options.nodes, 'gone')).toBe('알 수 없는 조직');
});
