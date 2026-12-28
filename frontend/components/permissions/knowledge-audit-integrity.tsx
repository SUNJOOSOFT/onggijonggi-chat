'use client';

/********************************************************
 파일명 : knowledge-audit-integrity.tsx (components/permissions)
 설 명 : 지식 감사 화면(이슈 #546)의 [무결성 검사]. 검사는 서버의 배경에서 돌아, 끝날 때까지 다시 읽는다. 마지막 검사에서 기록이
 어긋났으면 경고를 계속 보인다.
 *********************************************************/

import { useCallback, useEffect, useRef, useState } from 'react';

import { Button } from '@/components/ui/button';
import {
  type AuditVerification,
  fetchAuditVerification,
  startAuditVerification,
} from '@/lib/api/knowledge-audit';
import { breakLabel } from '@/lib/knowledge/audit';
import { messageOf } from './management-controls';

const POLL_MS = 3_000;
const SHOWN_BREAKS = 5;

/** reload가 바뀌면 결과를 다시 읽는다. 매시간 도는 검사가 새로 찾은 것이 있을 수 있다. */
export function AuditIntegrity({
  tenantKey,
  reload,
}: { tenantKey: string; reload: number }) {
  const [state, setState] = useState<AuditVerification | null>(null);
  const [error, setError] = useState('');

  /** 단추를 누르기 전에 알던 결과의 때. 끝나기를 기다리는 검사가 없으면 undefined다. */
  const known = useRef<string | null | undefined>(undefined);
  /** 마지막으로 보낸 것만 받는다. 검사를 시작하기 전에 떠난 조회가 늦게 오면 끝나지 못한 것으로 보인다. */
  const sequence = useRef(0);
  const starting = useRef(false);

  /**
   * 다음 상태를 받는다. 검사가 끝났는데 결과의 때가 누르기 전 그대로면 끝까지 돌지 못한 것이다. 도는 중에 읽은 때와 견주면 안 된다 —
   * 검사가 막 끝나는 순간에는 "도는 중"과 새 결과가 함께 온다.
   */
  const accept = useCallback((next: AuditVerification) => {
    setState(next);
    setError(
      !next.running && next.checkedAt === known.current
        ? '검사를 끝내지 못했어요. 잠시 뒤 다시 검사해 주세요.'
        : '',
    );
    if (!next.running) known.current = undefined;
  }, []);

  /** failed는 앞서 검사를 시작하지 못한 까닭이다. 다시 읽어도 도는 검사가 없으면 그대로 보인다. */
  const read = useCallback(
    async (failed = '') => {
      const request = ++sequence.current;
      try {
        const next = await fetchAuditVerification(tenantKey);
        if (request !== sequence.current) return;
        accept(next);
        if (failed && !next.running) setError(failed);
      } catch (reason) {
        if (request !== sequence.current) return;
        setError(failed || messageOf(reason, '검사 결과를 불러오지 못했어요.'));
        // 도는 중인지 알 수 없게 됐다. 단추를 다시 누를 수 있게 한다.
        setState((current) => current && { ...current, running: false });
      }
    },
    [tenantKey, accept],
  );

  // biome-ignore lint/correctness/useExhaustiveDependencies: reload가 바뀔 때마다 다시 읽는다. 올 때까지 있던 결과를 둔다.
  useEffect(() => {
    // 방금 시작한 검사의 답이 새 결과를 가져온다.
    if (!starting.current) void read();
  }, [read, reload]);
  useEffect(() => {
    if (!state?.running) return;
    const timer = setTimeout(() => void read(), POLL_MS);
    return () => clearTimeout(timer);
  }, [state, read]);
  useEffect(
    () => () => {
      ++sequence.current;
    },
    [],
  );

  async function start() {
    if (starting.current) return;
    starting.current = true;
    const request = ++sequence.current;
    setError('');
    known.current = state?.checkedAt;
    try {
      // 짧은 검사는 답이 오기 전에 끝난다.
      const next = await startAuditVerification(tenantKey);
      if (request === sequence.current) accept(next);
    } catch (reason) {
      known.current = undefined;
      if (request !== sequence.current) return;
      const failed = messageOf(reason, '검사를 시작하지 못했어요.');
      setError(failed);
      // 누르기 직전에 떠난 조회는 버렸다. 그 답에 새 어긋남이 있었을 수 있다.
      void read(failed);
    } finally {
      starting.current = false;
    }
  }

  const breaks = state?.breaks.slice(0, SHOWN_BREAKS) ?? [];
  return (
    <section aria-label="무결성 검사" className="flex flex-col gap-3 text-sm">
      {state !== null && state.breakCount > 0 && (
        <div
          role="alert"
          className="flex flex-col gap-1 rounded-lg border border-destructive bg-destructive/10 px-4 py-3 text-destructive"
        >
          <p className="font-medium">
            지식 변경 기록이 {state.breakCount}곳 어긋났습니다. 누가 기록을 직접
            고치거나 지웠을 수 있습니다. 서버 관리자에게 알려 주세요.
          </p>
          <ul className="list-inside list-disc">
            {breaks.map(({ seq, kind }) => (
              <li key={`${seq}-${kind}`}>
                기록 {seq}번: {breakLabel(kind)}
              </li>
            ))}
          </ul>
          {state.breakCount > breaks.length && (
            <p>외 {state.breakCount - breaks.length}곳</p>
          )}
        </div>
      )}
      <div className="flex flex-wrap items-center gap-3">
        <Button
          size="sm"
          variant="outline"
          disabled={state === null || state.running}
          onClick={() => void start()}
        >
          {state?.running ? '검사 중…' : '무결성 검사'}
        </Button>
        {state !== null && (
          <span aria-live="polite" className="text-muted-foreground">
            {state.checkedAt === null
              ? '아직 검사한 적이 없습니다.'
              : `마지막 검사: ${new Date(state.checkedAt).toLocaleString('ko-KR')} · 기록 ${state.lastSeq}건 · ${state.breakCount === 0 ? '정상' : '어긋남'}`}
          </span>
        )}
        {error && (
          <span role="alert" className="text-destructive">
            {error}
          </span>
        )}
        {error && state === null && (
          <Button size="sm" onClick={() => void read()}>
            다시 조회
          </Button>
        )}
      </div>
    </section>
  );
}
