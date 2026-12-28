/********************************************************
 파일명 : knowledge-attention.tsx (components/permissions)
 설 명 : 회사 전체에서 관리자가 볼 것을 모아 접어 두는 목록(이슈 #545·#540). [서류철]의 등급, [스킬]의 등급과 초안이 쓴다. 처리하면 서버의
 목록에서 빠지므로 읽음 표시가 없다.
 *********************************************************/

import { useState } from 'react';

import { Button } from '@/components/ui/button';

export function AttentionList<T>({
  label,
  items,
  describe,
  onOpen,
}: {
  label: string;
  items: readonly T[];
  describe: (item: T) => { id: string; title: string; note: string };
  onOpen: (item: T) => void;
}) {
  const [open, setOpen] = useState(false);
  if (items.length === 0) return null;
  return (
    <div className="rounded-lg border p-2 text-sm">
      <Button
        size="sm"
        variant="ghost"
        aria-expanded={open}
        onClick={() => setOpen((value) => !value)}
      >
        {label} {items.length}건
      </Button>
      {open && (
        <ul aria-label={label} className="max-h-64 overflow-y-auto">
          {items.map((item) => {
            const { id, title, note } = describe(item);
            return (
              <li key={id}>
                <button
                  type="button"
                  onClick={() => onOpen(item)}
                  className="w-full break-words rounded-md px-3 py-1.5 text-left hover:bg-muted focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                >
                  <span className="font-medium">{title}</span>{' '}
                  <span className="text-xs text-muted-foreground">{note}</span>
                </button>
              </li>
            );
          })}
        </ul>
      )}
    </div>
  );
}
