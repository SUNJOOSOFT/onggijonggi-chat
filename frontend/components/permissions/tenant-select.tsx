/********************************************************
 파일명 : tenant-select.tsx (components/permissions)
 설 명 : 관리 화면의 회사 고르기. 전문가 지식 관리(이슈 #538)와 지식 감사(이슈 #546)가 함께 쓴다.
 *********************************************************/

import type { AgentTenant } from '@/lib/api/agents';
import { fieldClass } from './management-controls';

export function TenantSelect({
  tenants,
  value,
  onChange,
}: {
  tenants: readonly AgentTenant[];
  value: string;
  onChange: (key: string) => void;
}) {
  return (
    <label className="text-sm">
      회사{' '}
      <select
        className={fieldClass}
        value={value}
        onChange={(event) => onChange(event.target.value)}
      >
        {tenants.map(({ key, name }) => (
          <option key={key} value={key}>
            {name} ({key})
          </option>
        ))}
      </select>
    </label>
  );
}
