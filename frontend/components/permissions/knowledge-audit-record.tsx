'use client';

/********************************************************
 파일명 : knowledge-audit-record.tsx (components/permissions)
 설 명 : 지식 감사 화면(이슈 #546)의 두 탭이 함께 쓰는 기록 한 줄의 단추와 내용. 내용은 읽기 전용이고, 열면 서버가 누가 열었는지
 남긴다. 고치는 화면으로 가는 길은 플랫폼 관리자에게만 보인다.
 *********************************************************/

import Link from 'next/link';
import {
  type ReactNode,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
} from 'react';

import { Button } from '@/components/ui/button';
import {
  type AuditChange,
  type AuditContent,
  type AuditMemoryPlace,
  type AuditOptions,
  type AuditReviewState,
  downloadAuditOriginal,
  fetchAuditContent,
  reviewAuditChange,
} from '@/lib/api/knowledge-audit';
import { messageOf } from './management-controls';

/** 종류마다 관리 화면의 탭. */
const TABS: Readonly<Record<string, string>> = {
  INSTRUCTION: 'instructions',
  SKILL: 'skills',
  MEMORY: 'memories',
};
const NOTHING: Readonly<Record<string, string>> = {
  INSTRUCTION: '저장한 지침이 없습니다.',
  SKILL: '승인하지 않은 초안이라 글을 보이지 않습니다.',
};

/** 두 탭이 받는 것. */
export interface AuditScope {
  tenantKey: string;
  manages: boolean;
  options: AuditOptions;
}

export const timeOf = (value: string) =>
  new Date(value).toLocaleString('ko-KR');

/** 방금 남긴 확인이나 되돌리기. 같은 것을 또 남겨도 다시 알리도록 객체로 둔다. */
export interface AuditNotice {
  text: string;
}

/**
 * 기록 목록 한 구역. [확인함]을 누르거나 되돌리면 그 단추나 줄이 사라지므로, 초점을 잃었으면 구역으로 옮기고 남겼다고 알린다. 그사이 다른 곳으로
 * 옮겨 간 초점은 뺏지 않는다.
 */
export function AuditSection({
  label,
  notice,
  children,
}: { label: string; notice: AuditNotice | null; children: ReactNode }) {
  const section = useRef<HTMLElement>(null);
  // 줄이 사라지는 것과 함께 옮긴다. 늦으면 그 틈에 화면 낭독기가 자리를 잃는다.
  useLayoutEffect(() => {
    if (notice && document.activeElement === document.body)
      section.current?.focus();
  }, [notice]);
  return (
    <section
      ref={section}
      tabIndex={-1}
      aria-label={`${label} 목록`}
      className="flex flex-col gap-3 focus:outline-none"
    >
      {notice && (
        <p role="status" className="text-sm">
          {notice.text}
        </p>
      )}
      {children}
    </section>
  );
}

export function AuditRecord({
  scope: { tenantKey, manages },
  record,
  label,
  onReviewed,
  actions,
  children,
}: {
  scope: AuditScope;
  record: {
    seq: number;
    kind: string;
    /** 등급의 기록이면 무엇의 등급인지. */
    gradeOf?: string | null;
    review: AuditReviewState;
    openable: boolean;
    memoryPlace?: AuditMemoryPlace | null;
  };
  /** 단추가 무엇에 대한 것인지. 같은 이름의 단추를 화면 낭독기가 가린다. */
  label: string;
  onReviewed: (change: AuditChange) => void;
  /** 단추 줄에 더할 것. */
  actions?: ReactNode;
  children: ReactNode;
}) {
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const { seq, review } = record;
  const kind =
    record.kind === 'GRADE' ? (record.gradeOf ?? 'FOLDER') : record.kind;
  // 기억의 글은 감사 화면에 없다. 관리자는 [기억] 탭에서 본다.
  const linked = record.openable || record.kind === 'MEMORY';

  async function confirm() {
    setBusy(true);
    setError('');
    try {
      onReviewed(await reviewAuditChange(tenantKey, seq));
    } catch (reason) {
      setError(
        messageOf(
          reason,
          '확인을 남겼는지 알 수 없어요. 연결을 확인하고 다시 눌러 주세요.',
        ),
      );
    } finally {
      setBusy(false);
    }
  }

  const button = { size: 'sm', variant: 'outline' } as const;
  return (
    <li
      tabIndex={-1}
      className="flex flex-col gap-2 rounded-lg border p-3 text-sm"
    >
      {children}
      <div className="flex flex-wrap items-center gap-2">
        {record.openable && (
          <Button
            {...button}
            aria-expanded={open}
            aria-label={`${label} ${open ? '내용 닫기' : '내용 보기'}`}
            onClick={() => setOpen((value) => !value)}
          >
            {open ? '내용 닫기' : '내용 보기'}
          </Button>
        )}
        {review === 'REVIEWABLE' && (
          <Button
            {...button}
            disabled={busy}
            aria-label={`${label} 확인함`}
            onClick={() => void confirm()}
          >
            확인함
          </Button>
        )}
        {review === 'OWN' && (
          <span className="text-xs text-muted-foreground">
            내가 바꾼 것이라 다른 사람이 확인해야 합니다.
          </span>
        )}
        {review === 'MANAGER' && (
          <span className="text-xs text-muted-foreground">
            내용은 회사 관리자가 [기억] 탭에서 확인합니다.
          </span>
        )}
        {actions}
        {manages && linked && (
          <Link
            className="text-xs underline underline-offset-2"
            href={`/admin/knowledge?tab=${TABS[kind] ?? 'documents'}&tenant=${encodeURIComponent(tenantKey)}${record.memoryPlace ? `&view=${record.memoryPlace.toLowerCase()}` : ''}`}
          >
            관리 화면에서 열기
          </Link>
        )}
      </div>
      {error && (
        <p role="alert" className="text-destructive">
          {error}
        </p>
      )}
      {open && <Content tenantKey={tenantKey} seq={seq} kind={kind} />}
    </li>
  );
}

function Content({
  tenantKey,
  seq,
  kind,
}: { tenantKey: string; seq: number; kind: string }) {
  const [content, setContent] = useState<AuditContent | null>(null);
  const [error, setError] = useState('');
  const alive = useRef(true);

  useEffect(() => {
    alive.current = true;
    fetchAuditContent(tenantKey, seq)
      .then((value) => {
        if (alive.current) setContent(value);
      })
      .catch((reason) => {
        if (alive.current)
          setError(messageOf(reason, '내용을 불러오지 못했어요.'));
      });
    return () => {
      alive.current = false;
    };
  }, [tenantKey, seq]);

  async function download(id: string, name: string) {
    setError('');
    try {
      const blob = await downloadAuditOriginal(tenantKey, seq, id);
      if (!alive.current) return;
      const url = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = url;
      link.download = name;
      link.click();
      // 같은 틱에 해제하면 일부 브라우저가 내려받기를 시작하기 전에 취소한다.
      setTimeout(() => URL.revokeObjectURL(url), 0);
    } catch (reason) {
      if (alive.current)
        setError(messageOf(reason, '원본을 내려받지 못했어요.'));
    }
  }

  return (
    <div className="flex flex-col gap-3 border-t pt-3">
      {error && (
        <p role="alert" className="text-destructive">
          {error}
        </p>
      )}
      {!error && content === null && <p>내용을 불러오는 중…</p>}
      {content?.deleted && <p>내용이 삭제됨</p>}
      {content && !content.deleted && content.versions.length === 0 && (
        <p>{NOTHING[kind] ?? '처리가 끝난 버전이 아직 없습니다.'}</p>
      )}
      {content?.versions.map(
        ({ version, before, after, graded, current, text, file }) => (
          <div key={version} className="flex flex-col gap-1">
            <h3 className="font-medium">
              {[
                `v${version}`,
                before && '바꾸기 전',
                after && '바꾼 뒤',
                graded && '등급을 바꾼 버전',
                current && '지금 쓰는 버전',
              ]
                .filter(Boolean)
                .join(' · ')}
            </h3>
            {file ? (
              <p className="flex flex-wrap items-center gap-2 break-all">
                {file.name} ({Math.ceil(file.size / 1024)}KB)
                <Button
                  size="sm"
                  variant="outline"
                  aria-label={`${file.name} v${version} 원본 받기`}
                  onClick={() => void download(file.id, file.name)}
                >
                  원본 받기
                </Button>
              </p>
            ) : text ? (
              <pre className="max-h-80 overflow-y-auto whitespace-pre-wrap break-words rounded-md bg-muted p-3 font-sans">
                {text}
              </pre>
            ) : (
              <p className="text-muted-foreground">비어 있음</p>
            )}
          </div>
        ),
      )}
    </div>
  );
}
