/********************************************************
 파일명 : use-knowledge-list.ts (components/permissions)
 설 명 : 조직 하나에 붙은 것의 목록을 읽고 바꾸는 흐름(이슈 #538·#540). [서류철]과 [스킬] 탭이 함께 쓴다.
 *********************************************************/

import { useCallback, useEffect, useRef, useState } from 'react';
import { toast } from 'sonner';

import { RbacApiError } from '@/lib/api/rbac-management';
import { messageOf } from './management-controls';

const POLL_MS = 10_000;

/** active인 동안 every(기본은 방 문서 화면과 같은 간격)마다 다시 읽는다. 가려진 탭은 쉬고, 다시 보이면 바로 읽는다. */
export function usePoll(
  active: boolean,
  idle: () => boolean,
  refresh: () => Promise<void>,
  every = POLL_MS,
) {
  useEffect(() => {
    if (!active) return;
    const poll = () => {
      if (document.visibilityState === 'hidden') return;
      if (idle()) void refresh();
    };
    const timer = setInterval(poll, every);
    document.addEventListener('visibilitychange', poll);
    return () => {
      clearInterval(timer);
      document.removeEventListener('visibilitychange', poll);
    };
  }, [active, idle, refresh, every]);
}

export function useKnowledgeList<T>({
  read,
  unread,
  refusal,
  onRead,
  onChanged,
  reloadTree,
}: {
  /** 목록을 읽는다. 값이 바뀌면 다시 읽으므로 useCallback으로 넘긴다. */
  read: () => Promise<T>;
  /** 목록을 못 읽었을 때의 말. */
  unread: string;
  /** 바꾸지 못한 이유의 말. */
  refusal: (reason: unknown) => string;
  /** 목록을 읽을 때마다 부른다. useCallback으로 넘긴다. */
  onRead?: (list: T) => void;
  /** 바꾸고 나면 부른다. 열린 창을 닫는다. */
  onChanged: () => void;
  reloadTree: () => Promise<void>;
}) {
  const [list, setList] = useState<T | null>(null);
  const [listError, setListError] = useState('');
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState('');
  const [notice, setNotice] = useState('');
  const sequence = useRef(0);
  const reading = useRef(false);
  const writing = useRef(false);
  const section = useRef<HTMLElement>(null);
  /** 창을 연 버튼이 곧 사라지거나(옮기기·삭제) 처리하는 동안 꺼지는가(새 버전). 그 버튼으로 초점을 돌려도 곧 잃는다. */
  const leaving = useRef(false);
  const mounted = useRef(false);
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);

  const refresh = useCallback(async () => {
    const request = ++sequence.current;
    reading.current = true;
    try {
      const result = await read();
      if (request !== sequence.current) return;
      setList(result);
      setListError('');
      onRead?.(result);
    } catch (reason) {
      if (request !== sequence.current) return;
      // 볼 수 없게 됐다는 답이면 보이던 목록도 치운다. 그 밖의 실패는 일시적이라 마지막 목록을 둔다.
      if (
        reason instanceof RbacApiError &&
        [401, 403, 404].includes(reason.status)
      )
        setList(null);
      setListError(messageOf(reason, unread));
    } finally {
      if (request === sequence.current) reading.current = false;
    }
  }, [read, unread, onRead]);
  useEffect(() => {
    void refresh();
    return () => {
      ++sequence.current;
    };
  }, [refresh]);

  /** 창을 열거나 닫을 때 앞 일의 말을 치운다. */
  function clear() {
    leaving.current = false;
    setFailure('');
    setNotice('');
  }

  /** title은 무엇을 바꾸는지, done은 바꾼 뒤의 말이다. leaves는 창을 연 버튼이 바꾼 뒤에 남지 않는지다. */
  async function change<R>(
    title: string,
    action: () => Promise<R>,
    done: string | ((result: R) => string),
    leaves = false,
  ) {
    if (writing.current) return;
    writing.current = true;
    // 바꾸기 전에 읽기 시작한 목록이 바꾼 뒤의 목록을 덮지 않게 한다.
    ++sequence.current;
    reading.current = false;
    setBusy(true);
    clear();
    try {
      const result = await action();
      leaving.current = leaves;
      onChanged();
      setNotice(typeof done === 'string' ? done : done(result));
    } catch (reason) {
      const text = refusal(reason);
      setFailure(text);
      // 답이 오기 전에 다른 조직이나 화면으로 갔으면 여기 적어도 보이지 않는다.
      if (!mounted.current) toast.error(`"${title}": ${text}`);
    } finally {
      writing.current = false;
      setBusy(false);
    }
    // 거절됐거나 답을 못 받았을 때도 지금 상태를 보여, 무엇이 달라졌는지 알 수 있게 한다.
    if (mounted.current) void refresh();
    void reloadTree();
  }

  return {
    list,
    listError,
    busy,
    failure,
    notice,
    /** 읽거나 바꾸는 중이 아니다. */
    idle: useCallback(() => !writing.current && !reading.current, []),
    refresh,
    refreshAll: () => {
      void refresh();
      void reloadTree();
    },
    clear,
    /** 바꾸기와 상관없는 알림을 보인다. */
    notify: setNotice,
    change,
    /** 목록을 감싼 자리. 돌아갈 버튼이 없을 때 초점이 간다. */
    section,
    /** 창이 닫힌 뒤 초점이 갈 곳(knowledge-document-dialogs.tsx). */
    returnTo: (opener: HTMLElement | null) =>
      leaving.current || !opener?.isConnected ? section.current : opener,
  };
}
