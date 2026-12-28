'use client';

/********************************************************
 파일명 : knowledge-audit.tsx (components/permissions)
 설 명 : 지식 감사 화면(/admin/knowledge-audit, 이슈 #546)의 틀. 플랫폼 관리자와 지식 감사자가 회사를 골라 [최근 바뀐 것]과
 [재확인 필요]를 본다. 무결성 검사 결과는 탭과 상관없이 맨 위에 두어, 어긋났으면 경고가 계속 보인다.
 *********************************************************/

import { useEffect, useState } from 'react';

import { SidebarToggle } from '@/components/sidebar-toggle';
import { Button } from '@/components/ui/button';
import {
  type AuditOptions,
  type AuditTenants,
  fetchAuditOptions,
  fetchAuditTenants,
} from '@/lib/api/knowledge-audit';
import { AuditChanges } from './knowledge-audit-changes';
import { AuditIntegrity } from './knowledge-audit-integrity';
import { AuditRecheck } from './knowledge-audit-recheck';
import { messageOf } from './management-controls';
import { TabList, tabPanel } from './tab-list';
import { TenantSelect } from './tenant-select';

const TABS = [
  { key: 'changes', label: '최근 바뀐 것' },
  { key: 'recheck', label: '재확인 필요' },
] as const;
type Tab = (typeof TABS)[number]['key'];

export function KnowledgeAudit() {
  const [access, setAccess] = useState<AuditTenants | null>(null);
  const [tenantKey, setTenantKey] = useState('');
  const [error, setError] = useState('');
  const [retry, setRetry] = useState(0);

  // biome-ignore lint/correctness/useExhaustiveDependencies: 재시도 버튼이 회사 목록을 다시 읽는다.
  useEffect(() => {
    let alive = true;
    setError('');
    fetchAuditTenants()
      .then((value) => {
        if (!alive) return;
        setAccess(value);
        setTenantKey(value.tenants[0]?.key ?? '');
      })
      .catch((reason) => {
        if (alive)
          setError(messageOf(reason, '회사 목록을 불러오지 못했어요.'));
      });
    return () => {
      alive = false;
    };
  }, [retry]);

  return (
    <div className="flex h-dvh flex-col">
      <header className="flex items-center gap-2 border-b px-3 py-2">
        <SidebarToggle />
        <h1 className="text-sm font-semibold">지식 감사</h1>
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
        {!error && access === null && <p>불러오는 중…</p>}
        {access?.tenants.length === 0 && <p>활성 상태인 회사가 없습니다.</p>}
        {access && tenantKey && (
          <>
            <TenantSelect
              tenants={access.tenants}
              value={tenantKey}
              onChange={setTenantKey}
            />
            <TenantAudit
              key={tenantKey}
              tenantKey={tenantKey}
              manages={access.manages}
            />
          </>
        )}
      </div>
    </div>
  );
}

/** 고른 회사 하나. 이름표(조직 · 사람 · 등급)를 먼저 읽어 두 탭이 함께 쓴다. */
function TenantAudit({
  tenantKey,
  manages,
}: { tenantKey: string; manages: boolean }) {
  const [tab, setTab] = useState<Tab>(TABS[0].key);
  const [options, setOptions] = useState<AuditOptions | null>(null);
  const [error, setError] = useState('');
  const [retry, setRetry] = useState(0);

  // biome-ignore lint/correctness/useExhaustiveDependencies: 재시도 버튼과 [새로고침]이 다시 읽는다. 올 때까지 있던 이름표를 둔다.
  useEffect(() => {
    let alive = true;
    setError('');
    fetchAuditOptions(tenantKey)
      .then((value) => {
        if (alive) setOptions(value);
      })
      .catch((reason) => {
        if (alive)
          setError(messageOf(reason, '회사의 조직을 불러오지 못했어요.'));
      });
    return () => {
      alive = false;
    };
  }, [tenantKey, retry]);

  const common = options && { tenantKey, manages, options };
  return (
    <>
      <AuditIntegrity tenantKey={tenantKey} reload={retry} />
      <TabList
        id="audit"
        label="지식 감사 구분"
        tabs={TABS}
        selected={tab}
        onOpen={(key) => {
          setTab(key);
          return true;
        }}
      />
      <div {...tabPanel('audit', tab)} className="flex flex-col gap-5">
        {error && (
          <div role="alert" className="text-sm">
            {error}{' '}
            <Button size="sm" onClick={() => setRetry((value) => value + 1)}>
              다시 조회
            </Button>
          </div>
        )}
        {!error && !common && <p>불러오는 중…</p>}
        {common && tab === 'changes' && (
          <AuditChanges
            {...common}
            reloadOptions={() => setRetry((value) => value + 1)}
          />
        )}
        {common && tab === 'recheck' && <AuditRecheck {...common} />}
      </div>
    </>
  );
}
