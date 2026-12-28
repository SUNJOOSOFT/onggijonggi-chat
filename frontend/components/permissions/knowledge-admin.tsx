'use client';

/********************************************************
 파일명 : knowledge-admin.tsx (components/permissions)
 설 명 : 전문가 지식 관리 화면(/admin/knowledge, 이슈 #538)의 틀. 회사를 한 번 고르면 [지침], [서류철], [스킬] 탭이 그 회사를 함께 쓴다.
 탭은 주소(?tab=)에 담는다. 저장하지 않은 글이 있으면 회사나 탭을 바꾸거나 화면을 떠나기 전에 묻는다.
 *********************************************************/

import { usePathname, useRouter, useSearchParams } from 'next/navigation';
import { type KeyboardEvent, useCallback, useEffect, useState } from 'react';

import { SidebarToggle } from '@/components/sidebar-toggle';
import { Button } from '@/components/ui/button';
import { type AgentTenant, listAgentTenants } from '@/lib/api/agents';
import { cn } from '@/lib/utils';
import { AgentInstructions, type MarkDirty } from './agent-instructions-admin';
import { KnowledgeDocuments } from './knowledge-documents';
import { KnowledgeSkills } from './knowledge-skills';
import { fieldClass, messageOf } from './management-controls';

const LEAVE_QUESTION =
  '저장하지 않은 글이 있어요. 저장하지 않고 이동할까요? 쓰던 글은 사라집니다.';

/** 보이는 순서. 맨 앞이 기본 탭이다. */
const TABS = [
  { key: 'instructions', label: '지침' },
  { key: 'documents', label: '서류철' },
  { key: 'skills', label: '스킬' },
] as const;
type Tab = (typeof TABS)[number]['key'];

export function KnowledgeAdmin() {
  const [tenants, setTenants] = useState<AgentTenant[] | null>(null);
  const [tenantKey, setTenantKey] = useState('');
  const [error, setError] = useState('');
  const [retry, setRetry] = useState(0);
  const [dirty, markDirty] = useDirtySlots();
  useLeaveGuard(dirty);
  const router = useRouter();
  const pathname = usePathname();
  const requested = useSearchParams().get('tab');
  const tab: Tab =
    TABS.find(({ key }) => key === requested)?.key ?? TABS[0].key;
  const tenant = tenants?.find(({ key }) => key === tenantKey);

  // biome-ignore lint/correctness/useExhaustiveDependencies: 재시도 버튼이 회사 목록을 다시 읽는다.
  useEffect(() => {
    let alive = true;
    setError('');
    listAgentTenants()
      .then((values) => {
        if (!alive) return;
        setTenants(values);
        setTenantKey(values[0]?.key ?? '');
      })
      .catch((reason) => {
        if (alive)
          setError(messageOf(reason, '회사 목록을 불러오지 못했어요.'));
      });
    return () => {
      alive = false;
    };
  }, [retry]);

  const mayLeave = () => !dirty || window.confirm(LEAVE_QUESTION);
  /** 주소를 쌓지 않고 바꾼다. 쌓으면 뒤로 가기가 묻지 않고 탭을 바꿔 쓰던 글이 사라진다. */
  function open(next: Tab) {
    if (next === tab || !mayLeave()) return false;
    router.replace(`${pathname}?tab=${next}`, { scroll: false });
    return true;
  }
  /** 좌우 화살표로 탭을 옮긴다(WAI-ARIA 탭 패턴). */
  function moveTab(event: KeyboardEvent<HTMLDivElement>) {
    const step = { ArrowRight: 1, ArrowLeft: -1 }[event.key];
    if (!step) return;
    event.preventDefault();
    const index = TABS.findIndex(({ key }) => key === tab);
    const next = TABS[(index + step + TABS.length) % TABS.length].key;
    if (open(next)) document.getElementById(`knowledge-tab-${next}`)?.focus();
  }

  return (
    <div className="flex h-dvh flex-col">
      <header className="flex items-center gap-2 border-b px-3 py-2">
        <SidebarToggle />
        <h1 className="text-sm font-semibold">전문가 지식 관리</h1>
      </header>
      <div className="mx-auto flex w-full max-w-5xl flex-1 flex-col gap-5 overflow-y-auto p-4 md:p-6">
        {error && (
          <div role="alert">
            {error}{' '}
            <Button onClick={() => setRetry((value) => value + 1)}>
              다시 조회
            </Button>
          </div>
        )}
        {!error && tenants === null && <p>불러오는 중…</p>}
        {tenants?.length === 0 && <p>활성 상태인 회사가 없습니다.</p>}
        {tenants && tenant && (
          <>
            <label className="text-sm">
              회사{' '}
              <select
                className={fieldClass}
                value={tenantKey}
                onChange={(event) => {
                  if (mayLeave()) setTenantKey(event.target.value);
                }}
              >
                {tenants.map(({ key, name }) => (
                  <option key={key} value={key}>
                    {name} ({key})
                  </option>
                ))}
              </select>
            </label>
            <div
              role="tablist"
              aria-label="전문가 지식 구분"
              className="flex shrink-0 gap-1 border-b"
              onKeyDown={moveTab}
            >
              {TABS.map(({ key, label }) => (
                <button
                  key={key}
                  type="button"
                  role="tab"
                  id={`knowledge-tab-${key}`}
                  aria-selected={key === tab}
                  aria-controls="knowledge-tabpanel"
                  tabIndex={key === tab ? 0 : -1}
                  onClick={() => open(key)}
                  className={cn(
                    '-mb-px border-b-2 px-3 py-2 text-sm font-medium transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring',
                    key === tab
                      ? 'border-primary text-foreground'
                      : 'border-transparent text-muted-foreground hover:text-foreground',
                  )}
                >
                  {label}
                </button>
              ))}
            </div>
            <div
              role="tabpanel"
              id="knowledge-tabpanel"
              aria-labelledby={`knowledge-tab-${tab}`}
              className="flex flex-col gap-5"
            >
              {tab === 'instructions' && (
                <AgentInstructions
                  key={tenantKey}
                  tenantKey={tenantKey}
                  onDirty={markDirty}
                />
              )}
              {tab === 'documents' && (
                <KnowledgeDocuments key={tenantKey} tenant={tenant} />
              )}
              {tab === 'skills' && (
                <KnowledgeSkills
                  key={tenantKey}
                  tenant={tenant}
                  onDirty={markDirty}
                  mayLeave={mayLeave}
                />
              )}
            </div>
          </>
        )}
      </div>
    </div>
  );
}

/** 저장하지 않은 글이 있는 칸을 모은다. */
function useDirtySlots(): [boolean, MarkDirty] {
  const [keys, setKeys] = useState<readonly string[]>([]);
  const mark = useCallback<MarkDirty>((key, dirty) => {
    setKeys((current) => {
      if (current.includes(key) === dirty) return current;
      return dirty
        ? [...current, key]
        : current.filter((value) => value !== key);
    });
  }, []);
  return [keys.length > 0, mark];
}

/**
 * 저장하지 않은 글이 있으면 떠나기 전에 묻는다. 탭 닫기·새로고침은 beforeunload가, 앱 안의 링크와 "새 대화"·로그아웃 버튼
 * (data-leaves-page)은 누르는 순간이 맡는다. 앱 안의 뒤로 가기는 막지 못한다 — Next가 이동을 멈출 길을 주지 않는다.
 */
function useLeaveGuard(active: boolean) {
  useEffect(() => {
    if (!active) return;
    const onUnload = (event: BeforeUnloadEvent) => event.preventDefault();
    const onClick = (event: MouseEvent) => {
      if (event.button !== 0) return;
      // 링크는 새 탭으로 열면 이 화면을 떠나지 않는다. 버튼은 보조 키와 상관없이 떠난다.
      const newTab = event.ctrlKey || event.metaKey || event.shiftKey;
      const leaving = (event.target as Element | null)?.closest(
        newTab
          ? '[data-leaves-page]'
          : 'a[href]:not([target="_blank"]), [data-leaves-page]',
      );
      if (!leaving || window.confirm(LEAVE_QUESTION)) return;
      event.preventDefault();
      event.stopPropagation();
    };
    window.addEventListener('beforeunload', onUnload);
    window.addEventListener('click', onClick, true);
    return () => {
      window.removeEventListener('beforeunload', onUnload);
      window.removeEventListener('click', onClick, true);
    };
  }, [active]);
}
