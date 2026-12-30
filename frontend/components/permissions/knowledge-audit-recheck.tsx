'use client';

/********************************************************
 파일명 : knowledge-audit-recheck.tsx (components/permissions)
 설 명 : 지식 감사 화면(이슈 #546)의 [재확인 필요] 탭. 정해진 기간 동안 아무도 바꾸거나 확인하지 않은 서류철, 스킬, 지침, 확정 기억을 보인다. 내가 확인할
 수 있는 것이 먼저이고 그 안에서 오래된 순서다. [확인함]을 누르면 목록에서 빠진다. 기억의 글은 여기에 없어, 글을 볼 수 있는 플랫폼 관리자만 기억을 확인한다.
 *********************************************************/

import { useCallback, useEffect, useRef, useState } from 'react';

import { Button } from '@/components/ui/button';
import {
  type AuditRecheckItem,
  fetchAuditRecheck,
} from '@/lib/api/knowledge-audit';
import {
  actorLabel,
  markName,
  nodeLabel,
  targetLabel,
} from '@/lib/knowledge/audit';
import {
  type AuditNotice,
  AuditRecord,
  type AuditScope,
  AuditSection,
  timeOf,
} from './knowledge-audit-record';
import { messageOf } from './management-controls';

export function AuditRecheck(scope: AuditScope) {
  const { tenantKey, options } = scope;
  const [due, setDue] = useState<{
    total: number;
    items: AuditRecheckItem[];
  } | null>(null);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState<AuditNotice | null>(null);
  const sequence = useRef(0);

  const reload = useCallback(async () => {
    const request = ++sequence.current;
    try {
      const value = await fetchAuditRecheck(tenantKey);
      if (request !== sequence.current) return;
      setDue(value);
      setError('');
    } catch (reason) {
      if (request === sequence.current)
        setError(messageOf(reason, '목록을 불러오지 못했어요.'));
    }
  }, [tenantKey]);
  useEffect(() => {
    void reload();
    return () => {
      ++sequence.current;
    };
  }, [reload]);

  return (
    <AuditSection label="재확인 필요" notice={notice}>
      <p className="text-sm">
        오랫동안 아무도 바꾸거나 확인하지 않은 서류철, 스킬, 지침, 기억입니다.
        내용이 지금도 맞으면 [확인함]을 눌러 주세요. 기억의 글은 이 화면에
        보이지 않으며, 내용은 회사 관리자가 [기억] 탭에서 확인합니다.
      </p>
      {error && (
        <div role="alert" className="text-sm">
          {error}{' '}
          <Button size="sm" onClick={() => void reload()}>
            다시 조회
          </Button>
        </div>
      )}
      {!error && due === null && <p>불러오는 중…</p>}
      {due?.total === 0 && <p>재확인할 것이 없습니다.</p>}
      {due !== null && due.total > due.items.length && (
        <p className="text-sm">
          모두 {due.total}건 가운데 {due.items.length}건입니다. 내가 확인할 수
          있는 것부터 오래된 순서로 보입니다.{' '}
          <Button size="sm" variant="outline" onClick={() => void reload()}>
            다시 조회
          </Button>
        </p>
      )}
      <ul aria-label="재확인 필요" className="flex flex-col gap-3">
        {due?.items.map((item) => {
          const { memory } = item;
          // 기억은 이름이 없어, 단추들이 서로 구분되게 어느 기억인지 덧붙인다.
          const label = memory
            ? [
                targetLabel(item),
                item.nodeId && nodeLabel(options.nodes, item.nodeId),
                memory.agents.map(markName).join(' · '),
                `${timeOf(memory.savedAt)} 저장`,
              ]
                .filter(Boolean)
                .join(' · ')
            : targetLabel(item);
          return (
            <AuditRecord
              key={`${item.kind}-${item.seq}`}
              scope={scope}
              record={{
                ...item,
                openable: !memory,
                memoryPlace: memory && 'CONFIRMED',
              }}
              label={label}
              onReviewed={() => {
                // 확인하기 전에 떠난 조회가 늦게 와서 되돌려 놓지 않게 한다.
                ++sequence.current;
                setNotice({ text: `확인했다고 남겼어요: ${label}` });
                setDue(
                  (current) =>
                    current && {
                      total: current.total - 1,
                      items: current.items.filter(
                        ({ seq }) => seq !== item.seq,
                      ),
                    },
                );
              }}
            >
              <p className="break-words font-medium">{label}</p>
              <p className="text-xs text-muted-foreground">
                {memory
                  ? `답변에 ${memory.uses}번 쓰임 · `
                  : item.nodeId &&
                    `${nodeLabel(options.nodes, item.nodeId)} · `}
                마지막 확인: {timeOf(item.checkedAt)} · 마지막으로 바꾼 사람:{' '}
                {item.review === 'OWN'
                  ? '나'
                  : actorLabel({
                      actorName: item.changedBy,
                      source: item.source,
                    })}
              </p>
            </AuditRecord>
          );
        })}
      </ul>
    </AuditSection>
  );
}
