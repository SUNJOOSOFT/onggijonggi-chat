'use client';

import {
  createContext,
  type KeyboardEvent,
  type ReactNode,
  useCallback,
  useContext,
  useEffect,
  useRef,
  useState,
} from 'react';
import {
  FileDown,
  FileText,
  MoreHorizontal,
  Paperclip,
  Pin,
  RefreshCw,
  Upload,
} from 'lucide-react';
import { useMediaQuery } from 'usehooks-ts';
import {
  AlertDialog,
  AlertDialogAction,
  AlertDialogCancel,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogTitle,
} from '@/components/ui/alert-dialog';
import {
  GradeChip,
  GradeTag,
  GradesContext,
  NO_GRADES,
} from '@/components/grade-chip';
import { GradeDialog } from '@/components/grade-dialog';
import { Button } from '@/components/ui/button';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import {
  Sheet,
  SheetContent,
  SheetDescription,
  SheetHeader,
  SheetTitle,
  SheetTrigger,
} from '@/components/ui/sheet';
import { hoverScrollbar } from '@/lib/hover-scrollbar';
import { cn } from '@/lib/utils';
import {
  changeThreadDocument,
  changeThreadDocumentGrade,
  downloadThreadAttachment,
  downloadThreadDocument,
  downloadThreadOutput,
  listThreadDocuments,
  listThreadOutputs,
  registerThreadAttachment,
  uploadThreadDocument,
  type ThreadDocument,
  type ThreadDocumentAction,
  type ThreadDocumentGradeChange,
  type ThreadDocumentsListing,
  type ThreadOutput,
} from '@/lib/api/thread-documents';
import { useRateLimit, useRateLimitRecovery } from '@/lib/api/rate-limit';

/** 창 폭 때문에 패널이 켜지거나 꺼지는 전환이 직전 조회로부터 이 시간 안이면 목록을 다시 읽지 않는다. */
const PANEL_REREAD_GAP_MS = 5_000;

const statuses: Record<string, string> = {
  UPLOADING: '원본 저장 중',
  PENDING: '처리 대기',
  PROCESSING: '처리 중',
  READY: '검색 준비 완료',
  FAILED: '처리 실패',
};

/** 처리 상태와 고정 여부를 "AI가 이 문서를 쓰는가" 기준의 배지 하나로 합친다. */
function StatusBadge({ doc }: { doc: ThreadDocument }) {
  const using = doc.pinned && doc.status === 'READY';
  const tone = using
    ? 'bg-emerald-100 text-emerald-800 dark:bg-emerald-900/40 dark:text-emerald-300'
    : doc.status === 'FAILED'
      ? 'bg-destructive/10 text-destructive'
      : doc.status === 'READY'
        ? 'bg-muted text-muted-foreground'
        : 'bg-amber-100 text-amber-800 dark:bg-amber-900/40 dark:text-amber-300';
  return (
    <span className={cn('rounded-full px-2 py-0.5 font-medium', tone)}>
      {using ? '답변에 사용 중' : (statuses[doc.status] ?? doc.status)}
    </span>
  );
}

/** 접근권이 사라졌다는 응답이면 목록을 지운다. 그 밖의 실패(네트워크·5xx·429)는 일시적이라 마지막 목록을 유지한다. */
function revoked(cause: unknown): boolean {
  const status = (cause as { status?: unknown } | null)?.status;
  return status === 401 || status === 403 || status === 404;
}
/** 요청 한도(429)다. 위쪽 배너가 이미 알리므로 패널에는 오류 문구를 띄우지 않는다. */
function rateLimited(cause: unknown): boolean {
  return (cause as { status?: unknown } | null)?.status === 429;
}
function aborted(cause: unknown): boolean {
  return cause instanceof DOMException && cause.name === 'AbortError';
}
function messageOf(cause: unknown, fallback: string): string {
  return cause instanceof Error && cause.message ? cause.message : fallback;
}

type ThreadDocumentsContext = {
  available: boolean;
  listing: ThreadDocumentsListing | null;
  total: number;
  pinned: number;
  busy: boolean;
  refresh: () => Promise<void>;
  /** 등록·목록 본문. 시트(좁은 화면)와 오른쪽 패널(넓은 화면) 중 보이는 한 곳에서만 그린다. */
  body: ReactNode;
  sheetOpen: boolean;
  setSheetOpen: (open: boolean) => void;
  setPanelActive: (active: boolean) => void;
};
const Context = createContext<ThreadDocumentsContext | null>(null);

type DocumentsTab = 'documents' | 'outputs' | 'attachments';

function useDocuments(): ThreadDocumentsContext {
  const value = useContext(Context);
  if (!value) throw new Error('ThreadDocumentsProvider 안에서 써야 합니다.');
  return value;
}

/**
 * 일회성 첨부와 별도로, 생성된 방에 남기는 검색용 문서의 등록·고정을 관리한다.
 * 상태는 방마다 한 곳에 두고, 좁은 화면은 헤더 버튼의 시트(ThreadDocumentsButton)로,
 * 넓은 화면은 오른쪽 패널(ThreadDocumentsPanel)로 같은 목록을 보여 준다. 폴링은 둘 중 하나가 보일 때만 한다.
 * 이 방에 보낸 채팅 첨부도 같은 목록 응답에 실려 오고, 원본 내려받기와 방 문서 등록을 여기서 한다.
 * AI가 만든 문서(출력)는 별도 API로 읽어 같은 패널의 "출력" 탭에 보이고 내려받기만 한다. 방 문서·출력·채팅 첨부는 탭으로 나눠 한 번에 하나만 보인다.
 * attachmentCount는 화면에 받은 메시지의 첨부 수다. 바뀌면 폴링을 기다리지 않고 바로 다시 읽는다.
 * senderNames는 subject → 표시 이름이다. 첨부를 보낸 사람 이름을 화면이 이미 받은 메시지 작성자에서 찾는다.
 */
export function ThreadDocumentsProvider({
  threadId,
  available = true,
  attachmentCount = 0,
  senderNames,
  children,
}: {
  threadId: string;
  available?: boolean;
  attachmentCount?: number;
  senderNames?: ReadonlyMap<string, string>;
  children: ReactNode;
}) {
  const [sheetOpen, setSheetOpen] = useState(false);
  const [panelActive, setPanelActive] = useState(false);
  const open = sheetOpen || panelActive;
  const [listing, setListing] = useState<ThreadDocumentsListing | null>(null);
  // 출력은 방 문서와 따로 읽는다. 출력 조회가 실패해도 방 문서 목록은 그대로 보여 준다.
  const [outputs, setOutputs] = useState<ThreadOutput[] | null>(null);
  const [outputError, setOutputError] = useState('');
  // 출력을 볼 권한이 없다는 응답(401·403·404)을 받았을 때만 출력 탭을 숨긴다. 한도(429)·네트워크 오류로 못 읽은 것은 탭을 남겨 둔다.
  const [outputsDenied, setOutputsDenied] = useState(false);
  const [file, setFile] = useState<File | null>(null);
  const [dragging, setDragging] = useState(false);
  // 조회 오류는 다음 조회 성공이 지우고, 변경·내려받기 오류는 사용자가 다음 작업을 할 때까지 남긴다.
  const [listError, setListError] = useState('');
  // 목록·출력 조회가 요청 한도(429)로 실패했다. 다음 조회가 성공하면 지운다.
  const [listLimited, setListLimited] = useState(false);
  const [outputsLimited, setOutputsLimited] = useState(false);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  // 요청 한도에 걸려 있는 동안은 파일 올리기를 잠근다(이슈 #509). 파일을 고른 뒤에 실패하면 다시 골라야 해서다.
  // 이유는 위쪽 배너가 알리므로 패널에는 문구를 두지 않고 흐리게 한 채, 마우스를 올리면 title로만 알린다.
  const uploadLimited = useRateLimit().writesLimited;
  const [confirmation, setConfirmation] = useState<string | null>(null);
  // 등급 변경 창을 연 순간의 문서다. 폴링이 목록을 바꿔도 이 값은 그대로 둔다.
  const [grading, setGrading] = useState<ThreadDocument | null>(null);
  // 방 문서·출력·채팅 첨부를 탭으로 나눠 한 번에 하나만 보인다. 좁은 패널에 셋을 쌓아 높이를 쪼개면 어느 것도 제대로 안 보여서다.
  const [tab, setTab] = useState<DocumentsTab>('documents');
  const sequence = useRef(0);
  // 마지막으로 읽기 시작한 시각. 패널이 보이게 되는 전환이 곧바로 같은 목록을 또 읽지 않게 하는 데 쓴다.
  const lastRead = useRef(0);
  // 효과가 open 변화만으로 다시 돌 때 패널 때문인지 시트 때문인지 가리려고 최신 값을 담아 둔다.
  const panelActiveRef = useRef(false);
  panelActiveRef.current = panelActive;
  const sheetOpenRef = useRef(false);
  sheetOpenRef.current = sheetOpen;
  const prevPanelActive = useRef(false);
  const alive = useRef(true);
  const writing = useRef(false);
  const uploadId = useRef<string | null>(null);
  const changes = useRef(
    new Map<string, { action: ThreadDocumentAction; id: string }>(),
  );
  const scope = useRef(0);
  const reading = useRef(false);
  const request = useRef<AbortController | null>(null);
  const input = useRef<HTMLInputElement>(null);

  const refresh = useCallback(async () => {
    const version = ++sequence.current;
    lastRead.current = Date.now();
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    reading.current = true;
    try {
      const outputRead = listThreadOutputs(threadId, controller.signal).then(
        (value) => ({ value }),
        (cause: unknown) => ({ cause }),
      );
      const [next, read] = await Promise.all([
        listThreadDocuments(threadId, controller.signal),
        outputRead,
      ]);
      if (alive.current && version === sequence.current) {
        setListing(next);
        if ('value' in read) {
          setOutputs(read.value);
          setOutputsDenied(false);
          setOutputsLimited(false);
          setOutputError('');
        } else if (!aborted(read.cause)) {
          if (revoked(read.cause)) {
            setOutputs(null);
            setOutputsDenied(true);
          }
          const limited = rateLimited(read.cause);
          setOutputsLimited(limited);
          setOutputError(
            limited ? '' : messageOf(read.cause, '출력을 불러오지 못했어요.'),
          );
        }
        setConfirmation((id) =>
          id && next.documents.some((doc) => doc.id === id && doc.canDelete)
            ? id
            : null,
        );
        setGrading((open) =>
          open && next.documents.some((doc) => doc.id === open.id)
            ? open
            : null,
        );
        setListError('');
        setListLimited(false);
        // 조회가 보여 준 최신 상태를 기준으로 다시 고르게 한다. 실패 뒤 재시도용으로 남긴 요청 UUID를 오래 두면,
        // 그사이 남이 반대로 바꾼 뒤 같은 버튼을 눌렀을 때 서버가 옛 요청의 재전송으로 보고 아무것도 바꾸지 않는다.
        changes.current.clear();
      }
    } catch (cause) {
      if (alive.current && version === sequence.current) {
        if (revoked(cause)) {
          setListing(null);
          setOutputs(null);
          setOutputsDenied(true);
          setConfirmation(null);
          setGrading(null);
        }
        const limited = rateLimited(cause);
        setListLimited(limited);
        setListError(
          limited ? '' : messageOf(cause, '목록을 불러오지 못했어요.'),
        );
      }
      throw cause;
    } finally {
      if (version === sequence.current) reading.current = false;
    }
  }, [threadId]);

  useEffect(() => {
    alive.current = true;
    lastRead.current = 0;
    setListing(null);
    setOutputs(null);
    setOutputError('');
    setOutputsDenied(false);
    setOutputsLimited(false);
    setFile(null);
    setTab('documents');
    setConfirmation(null);
    setGrading(null);
    setListError('');
    setError('');
    setListLimited(false);
    setBusy(false);
    writing.current = false;
    uploadId.current = null;
    changes.current.clear();
    return () => {
      alive.current = false;
      scope.current += 1;
      request.current?.abort();
      reading.current = false;
      sequence.current += 1;
    };
  }, [threadId]);
  useEffect(() => {
    if (!available) return;
    // 닫힌 동안에도 헤더 버튼의 개수를 위해 한 번 읽는다. 열고 닫을 때마다 다시 읽는다.
    // 다만 창 폭이 기준선을 넘나들어 패널이 켜지거나 꺼진 것만이 이유라면, 방금 읽은 목록을 또 읽지 않는다 —
    // 방을 열 때 한 번, 패널이 켜질 때 한 번, 줄일 때 한 번씩 나가던 요청이다. 사용자가 시트를 여닫는 경우는 그대로 읽는다.
    const panelChanged = prevPanelActive.current !== panelActiveRef.current;
    prevPanelActive.current = panelActiveRef.current;
    const panelOnly = panelChanged && !sheetOpenRef.current;
    if (!(panelOnly && Date.now() - lastRead.current < PANEL_REREAD_GAP_MS)) {
      void refresh().catch(() => {});
    }
    if (!open) return;
    // 다른 참여자의 등록·처리 상태를 따라가는 폴링이다. 탭이 가려진 동안은 쉬고 돌아오면 바로 갱신한다.
    const poll = () => {
      if (document.visibilityState === 'hidden') return;
      if (!writing.current && !reading.current) void refresh().catch(() => {});
    };
    const timer = setInterval(poll, 10_000);
    document.addEventListener('visibilitychange', poll);
    return () => {
      clearInterval(timer);
      document.removeEventListener('visibilitychange', poll);
      sequence.current += 1;
      request.current?.abort();
      reading.current = false;
    };
  }, [open, available, refresh]);
  // 요청 한도(429)가 풀리면 다시 읽는다(이슈 #442). 닫힌 동안에는 폴링이 없어, 진입 때 못 읽은 헤더 개수가 그대로 남는다.
  const rateLimitRecovery = useRateLimitRecovery();
  // biome-ignore lint/correctness/useExhaustiveDependencies: 눈금이 오를 때만 다시 읽는다
  useEffect(() => {
    if (rateLimitRecovery === 0 || !available) return;
    if (!writing.current && !reading.current) void refresh().catch(() => {});
  }, [rateLimitRecovery]);
  // 첨부가 실린 메시지가 도착하면 그 첨부가 목록에 바로 보이게 한다. 처음 그릴 때는 위의 조회가 맡는다.
  const seenAttachments = useRef(attachmentCount);
  useEffect(() => {
    if (seenAttachments.current === attachmentCount) return;
    seenAttachments.current = attachmentCount;
    if (available && !writing.current && !reading.current)
      void refresh().catch(() => {});
  }, [attachmentCount, available, refresh]);

  async function mutate(action: () => Promise<unknown>, uploaded = false) {
    if (writing.current) return;
    writing.current = true;
    request.current?.abort();
    reading.current = false;
    sequence.current += 1;
    const generation = scope.current;
    setBusy(true);
    setError('');
    try {
      await action();
      if (!alive.current || generation !== scope.current) return;
      setConfirmation(null);
      setGrading(null);
      if (uploaded) {
        setFile(null);
        uploadId.current = null;
        if (input.current) input.current.value = '';
      }
      try {
        await refresh();
      } catch (cause) {
        // 패널을 접어 조회가 취소된 것은 실패가 아니다. 다시 펼치면 새로 조회한다.
        if (alive.current && generation === scope.current && !aborted(cause))
          setError(
            '변경은 저장됐지만 목록을 갱신하지 못했어요. 목록을 다시 조회해 주세요.',
          );
      }
    } catch (cause) {
      if (alive.current && generation === scope.current)
        setError(messageOf(cause, '문서를 변경하지 못했어요.'));
    } finally {
      if (alive.current && generation === scope.current) {
        writing.current = false;
        setBusy(false);
      }
    }
  }

  async function download(name: string, fetchOriginal: () => Promise<Blob>) {
    const generation = scope.current;
    setError('');
    try {
      const blob = await fetchOriginal();
      if (!alive.current || generation !== scope.current) return;
      const url = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = url;
      link.download = name;
      link.click();
      // 같은 틱에 해제하면 일부 브라우저가 내려받기를 시작하기 전에 취소한다.
      setTimeout(() => URL.revokeObjectURL(url), 0);
    } catch (cause) {
      if (alive.current && generation === scope.current)
        setError(messageOf(cause, '원본을 내려받지 못했어요.'));
    }
  }

  function change(id: string, action: ThreadDocumentAction) {
    if (writing.current) return;
    const pending = changes.current.get(id);
    const operation =
      pending?.action === action
        ? pending
        : { action, id: crypto.randomUUID() };
    changes.current.set(id, operation);
    void mutate(async () => {
      await changeThreadDocument(threadId, id, action, operation.id);
      if (changes.current.get(id) === operation) changes.current.delete(id);
    });
  }

  function changeGrade(id: string, value: ThreadDocumentGradeChange) {
    void mutate(async () => {
      try {
        await changeThreadDocumentGrade(threadId, id, value);
      } catch (cause) {
        // 창이 붙잡은 값이 이미 옛것이라 다시 보내도 같다. 새로 열어 지금 등급과 판정을 보게 한다.
        if ((cause as { status?: unknown } | null)?.status === 409)
          throw new Error(
            '그사이 등급이나 문서 상태가 바뀌었어요. 창을 닫고 다시 열어 확인해 주세요.',
          );
        throw cause;
      }
    });
  }

  /** 파일을 고르면 바로 등록한다. 실패하면 파일과 등록 UUID를 남겨 "다시 시도"가 같은 요청을 보낸다. */
  function upload(chosen: File, retry = false) {
    if (writing.current) return;
    if (!retry) {
      setFile(chosen);
      uploadId.current = null;
    }
    const id = uploadId.current ?? crypto.randomUUID();
    uploadId.current = id;
    void mutate(() => uploadThreadDocument(threadId, id, chosen), true);
  }

  function discard() {
    setFile(null);
    uploadId.current = null;
    setError('');
    if (input.current) input.current.value = '';
  }

  const target = listing?.documents.find((doc) => doc.id === confirmation);
  // 삭제 확인창이나 등급 변경 창이 열려 있으면 변경 오류는 그 안에 보인다(뒤 화면은 화면 낭독기에서 가려진다).
  const errors = [
    { key: 'list', message: listError },
    { key: 'outputs', message: outputError },
    { key: 'action', message: confirmation || grading ? '' : error },
  ].filter((entry) => entry.message);
  const total = listing?.documents.length ?? 0;
  const pinned = listing?.documents.filter((doc) => doc.pinned).length ?? 0;
  // 출력을 볼 권한이 없어지면 출력 탭이 사라지므로 방 문서 탭으로 돌아간다.
  const activeTab: DocumentsTab =
    tab === 'outputs' && outputsDenied ? 'documents' : tab;
  // 요청 한도(429)로 한 번도 못 읽은 목록의 탭은 흐리게 두고 누를 수 없게 한다. 설명은 위쪽 배너가 맡으므로 패널에는 문구를 두지 않는다.
  // 이미 읽어 둔 목록이 있으면 다시 읽기가 한도에 걸려도 그대로 보이고 탭도 누를 수 있다. 목록 조회가 먼저 실패하면 출력 결과는 반영되지 않으므로 출력은 목록 쪽 한도도 같이 본다.
  const listUnread = !listing && listLimited;
  const tabs: {
    key: DocumentsTab;
    label: string;
    count?: number;
    disabled: boolean;
  }[] = [
    {
      key: 'documents',
      label: '방 문서',
      count: listing?.documents.length,
      disabled: listUnread,
    },
    ...(outputsDenied
      ? []
      : [
          {
            key: 'outputs' as const,
            label: '출력',
            count: outputs?.length,
            disabled: !outputs && (outputsLimited || listLimited),
          },
        ]),
    {
      key: 'attachments',
      label: '채팅 첨부',
      count: listing?.attachments.length,
      disabled: listUnread,
    },
  ];
  /** 좌우 화살표·Home·End로 탭을 옮긴다(WAI-ARIA 탭 패턴). 옮기면 바로 그 탭을 보인다. 누를 수 없는 탭은 건너뛴다. */
  function moveTab(event: KeyboardEvent<HTMLDivElement>) {
    const enabled = tabs.filter((entry) => !entry.disabled);
    if (enabled.length === 0) return;
    const index = enabled.findIndex((entry) => entry.key === activeTab);
    const last = enabled.length - 1;
    let next = -1;
    if (event.key === 'ArrowRight') next = index === last ? 0 : index + 1;
    else if (event.key === 'ArrowLeft') next = index <= 0 ? last : index - 1;
    else if (event.key === 'Home') next = 0;
    else if (event.key === 'End') next = last;
    if (next < 0) return;
    event.preventDefault();
    const key = enabled[next].key;
    setTab(key);
    event.currentTarget
      .querySelector<HTMLButtonElement>(`#thread-documents-tab-${key}`)
      ?.focus();
  }

  const body = !available ? (
    <p className="text-sm text-muted-foreground">
      첫 메시지를 보내 방을 만든 뒤 등록할 수 있습니다. 일회성 첨부는 입력창에서
      사용해주세요.
    </p>
  ) : (
    <div className="flex min-h-0 flex-1 flex-col gap-3 text-sm">
      {errors.map(({ key, message }) => (
        <p key={key} role="alert" className="text-destructive">
          {message}
        </p>
      ))}
      <div
        role="tablist"
        aria-label="방 문서 구분"
        className="flex shrink-0 gap-1 border-b"
        onKeyDown={moveTab}
      >
        {tabs.map((entry) => {
          const selected = entry.key === activeTab;
          return (
            <button
              key={entry.key}
              type="button"
              role="tab"
              id={`thread-documents-tab-${entry.key}`}
              aria-selected={selected}
              aria-controls="thread-documents-tabpanel"
              tabIndex={selected && !entry.disabled ? 0 : -1}
              disabled={entry.disabled}
              onClick={() => setTab(entry.key)}
              className={cn(
                '-mb-px flex items-center gap-1 whitespace-nowrap border-b-2 px-2 py-1.5 text-xs font-medium transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-50',
                selected
                  ? 'border-primary text-foreground'
                  : 'border-transparent text-muted-foreground hover:text-foreground',
              )}
            >
              {entry.label}
              {entry.count !== undefined && ' '}
              {entry.count !== undefined && (
                <span className="rounded bg-muted px-1 tabular-nums">
                  {entry.count}
                </span>
              )}
            </button>
          );
        })}
      </div>
      <div
        role="tabpanel"
        id="thread-documents-tabpanel"
        aria-labelledby={`thread-documents-tab-${activeTab}`}
        className="flex min-h-0 flex-1 flex-col gap-3"
      >
        {activeTab === 'documents' && (
          <>
            {/* 고정·처리 상태에 대한 설명이라 방 문서 탭에만 두고, 목록을 읽은 뒤에 보인다. */}
            {listing && (
              <p className="text-xs text-muted-foreground">{guide}</p>
            )}
            {listing && !listing.canUpload && (
              <p className="text-muted-foreground">이 방은 읽기 전용입니다.</p>
            )}
            {listing?.canUpload && (
              <label
                className={cn(
                  'flex cursor-pointer flex-col items-center gap-1 rounded-lg border border-dashed p-4 text-center text-muted-foreground transition-colors hover:bg-muted/50 [&:has(:focus-visible)]:ring-2 [&:has(:focus-visible)]:ring-ring',
                  dragging && 'border-primary bg-muted/50',
                  // 잠가도 pointer-events는 둔다 — 없으면 끌어다 놓은 파일이 아래로 떨어져 브라우저가 그 파일을 열고 앱을 떠난다.
                  // 여기서 놓기를 받아 무시한다. 누르기는 안의 input이 꺼져 있어 파일 선택이 열리지 않는다.
                  (busy || uploadLimited) && 'cursor-not-allowed opacity-60',
                )}
                title={
                  uploadLimited
                    ? '요청이 많아 잠시 뒤 올릴 수 있어요.'
                    : undefined
                }
                onDragOver={(event) => {
                  event.preventDefault();
                  if (!busy && !uploadLimited) setDragging(true);
                }}
                onDragLeave={() => setDragging(false)}
                onDrop={(event) => {
                  event.preventDefault();
                  setDragging(false);
                  const dropped = event.dataTransfer.files?.[0];
                  if (dropped && !busy && !uploadLimited) upload(dropped);
                }}
              >
                <Upload className="size-5" />
                <span className="text-foreground">
                  파일을 끌어다 놓거나 눌러서 선택
                </span>
                <span className="text-xs">최대 10MB · TXT/MD/CSV/PDF/DOCX</span>
                <input
                  ref={input}
                  type="file"
                  aria-label="등록할 방 문서"
                  accept=".txt,.md,.csv,.pdf,.docx"
                  disabled={busy || uploadLimited}
                  className="sr-only"
                  onChange={(event) => {
                    const chosen = event.target.files?.[0];
                    if (chosen) upload(chosen);
                  }}
                />
              </label>
            )}
            {file && (
              <div className="flex items-center gap-2 rounded-lg border p-3">
                <FileText className="size-4 shrink-0 text-muted-foreground" />
                <span className="min-w-0 flex-1 truncate" title={file.name}>
                  {file.name}
                </span>
                {busy ? (
                  <span className="text-xs text-muted-foreground">
                    올리는 중…
                  </span>
                ) : (
                  <>
                    <Button
                      type="button"
                      variant="outline"
                      size="sm"
                      disabled={uploadLimited}
                      onClick={() => upload(file, true)}
                    >
                      다시 시도
                    </Button>
                    <Button
                      type="button"
                      variant="ghost"
                      size="sm"
                      onClick={discard}
                    >
                      취소
                    </Button>
                  </>
                )}
              </div>
            )}
            {listing?.documents.length === 0 && (
              <p className="py-6 text-center text-muted-foreground">
                등록된 문서가 없습니다.
              </p>
            )}
            {/* 처리 상태가 바뀌면 화면 낭독기가 알린다. 같은 내용의 폴링은 DOM이 바뀌지 않아 다시 읽지 않는다. */}
            {/* 파일이 많아도 업로드 영역은 위에 그대로 있고, 목록만 이 안에서 스크롤한다. 탭 안의 세 목록은 대화 영역처럼 마우스를 올릴 때만 스크롤바를 보인다(이슈 #479). */}
            <ul
              className={cn(
                'min-h-0 space-y-2 overflow-y-auto scrollbar-hover overscroll-contain pr-1',
                total > 0 && 'min-h-24',
              )}
              aria-live="polite"
              {...hoverScrollbar}
            >
              {listing?.documents.map((doc) => (
                <li
                  key={doc.id}
                  className="flex items-start gap-2 rounded-lg border p-3"
                >
                  <FileText className="mt-0.5 size-4 shrink-0 text-muted-foreground" />
                  <div className="min-w-0 flex-1">
                    {/* 버튼 이름은 짧게 두고, 어느 문서의 버튼인지는 설명으로 붙인다. */}
                    <p
                      id={`thread-document-${doc.id}`}
                      className="truncate font-medium"
                      title={doc.fileName}
                    >
                      {doc.fileName}
                    </p>
                    <div className="mt-1 flex flex-wrap items-center gap-x-2 gap-y-1 text-xs">
                      <StatusBadge doc={doc} />
                      <GradeChip doc={doc} names={listing.gradeNames} />
                      <span className="text-muted-foreground">
                        {Math.ceil(doc.size / 1024)}KB
                        {doc.pinned && doc.status !== 'READY'
                          ? ' · 고정됨'
                          : ''}
                      </span>
                    </div>
                    {doc.status === 'FAILED' && doc.pinned && (
                      // 검색 준비가 됐던 문서도 원본에서 다시 만들지 못하면 실패가 된다(#348). 고정돼 있어도 답변에서 빠진다는 것을 알린다.
                      <p className="mt-1 text-xs text-destructive">
                        {doc.canReprocess
                          ? '답변에 쓰이지 않습니다. 다시 처리해 주세요.'
                          : '답변에 쓰이지 않습니다. 올린 사람이나 방장이 다시 처리할 수 있어요.'}
                      </p>
                    )}
                    {doc.canReprocess && (
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        className="mt-2 h-7"
                        aria-describedby={`thread-document-${doc.id}`}
                        disabled={busy}
                        onClick={() => change(doc.id, 'reprocess')}
                      >
                        다시 처리
                      </Button>
                    )}
                  </div>
                  {(doc.pinned ? doc.canUnpin : doc.canPin) && (
                    <Button
                      type="button"
                      variant="ghost"
                      size="icon"
                      className={cn(
                        'size-8 shrink-0',
                        doc.pinned ? 'text-primary' : 'text-muted-foreground',
                      )}
                      aria-label={doc.pinned ? '고정 해제' : '고정'}
                      title={doc.pinned ? '고정 해제' : '고정'}
                      aria-describedby={`thread-document-${doc.id}`}
                      disabled={busy}
                      onClick={() =>
                        change(doc.id, doc.pinned ? 'unpin' : 'pin')
                      }
                    >
                      <Pin
                        className={cn('size-4', doc.pinned && 'fill-current')}
                      />
                    </Button>
                  )}
                  {/* 메뉴에서 삭제 확인창을 열므로 모달로 두지 않는다(닫히는 메뉴가 확인창의 포커스를 빼앗지 않게). */}
                  <DropdownMenu modal={false}>
                    <DropdownMenuTrigger asChild>
                      <Button
                        type="button"
                        variant="ghost"
                        size="icon"
                        className="size-8 shrink-0 text-muted-foreground"
                        aria-label="문서 작업"
                        aria-describedby={`thread-document-${doc.id}`}
                      >
                        <MoreHorizontal className="size-4" />
                      </Button>
                    </DropdownMenuTrigger>
                    <DropdownMenuContent align="end">
                      <DropdownMenuItem
                        disabled={busy || !doc.canReadOriginal}
                        onSelect={() =>
                          void download(doc.fileName, () =>
                            downloadThreadDocument(threadId, doc.id),
                          )
                        }
                      >
                        원본 내려받기
                      </DropdownMenuItem>
                      <DropdownMenuItem
                        disabled={busy || doc.gradeTargets.length === 0}
                        onSelect={() => {
                          setError('');
                          setGrading(doc);
                        }}
                      >
                        등급 변경
                      </DropdownMenuItem>
                      {doc.canDelete && (
                        <>
                          <DropdownMenuSeparator />
                          <DropdownMenuItem
                            className="text-destructive focus:text-destructive"
                            disabled={busy}
                            onSelect={() => setConfirmation(doc.id)}
                          >
                            삭제
                          </DropdownMenuItem>
                        </>
                      )}
                    </DropdownMenuContent>
                  </DropdownMenu>
                </li>
              ))}
            </ul>
          </>
        )}
        {activeTab === 'outputs' && outputs && (
          <>
            {outputs.length === 0 && (
              <p className="text-xs text-muted-foreground">
                <FileDown className="inline size-3.5 align-[-2px]" /> AI가 만든
                문서가 없습니다. AI에게 문서를 만들어 달라고 하면 여기에
                모입니다.
              </p>
            )}
            <ul
              className="min-h-0 space-y-2 overflow-y-auto scrollbar-hover overscroll-contain pr-1"
              aria-live="polite"
              {...hoverScrollbar}
            >
              {outputs.map((output) => (
                <li
                  key={output.id}
                  className="flex items-start gap-2 rounded-lg border p-3"
                >
                  <FileDown className="mt-0.5 size-4 shrink-0 text-muted-foreground" />
                  <div className="min-w-0 flex-1">
                    <p
                      id={`thread-output-${output.id}`}
                      className="truncate font-medium"
                      title={output.fileName}
                    >
                      {output.fileName}
                    </p>
                    <div className="mt-1 flex flex-wrap items-center gap-x-2 gap-y-1 text-xs text-muted-foreground">
                      {output.grade && <GradeTag grade={output.grade} />}
                      <span>
                        {[
                          output.fileKind,
                          `${Math.ceil(output.fileSize / 1024)}KB`,
                          senderNames?.get(output.authorSubject) ?? null,
                          new Date(output.createdAt).toLocaleString('ko-KR', {
                            dateStyle: 'short',
                            timeStyle: 'short',
                          }),
                        ]
                          .filter(Boolean)
                          .join(' · ')}
                      </span>
                    </div>
                  </div>
                  <Button
                    type="button"
                    variant="ghost"
                    size="icon"
                    className="size-8 shrink-0 text-muted-foreground"
                    aria-label="출력 내려받기"
                    title="내려받기"
                    aria-describedby={`thread-output-${output.id}`}
                    disabled={busy}
                    onClick={() =>
                      void download(output.fileName, () =>
                        downloadThreadOutput(threadId, output.id),
                      )
                    }
                  >
                    <FileDown className="size-4" />
                  </Button>
                </li>
              ))}
            </ul>
          </>
        )}
        {activeTab === 'attachments' && listing && (
          <>
            {listing.attachments.length === 0 && (
              <p className="text-xs text-muted-foreground">
                <Paperclip className="inline size-3.5 align-[-2px]" /> 보낸 채팅
                첨부가 없습니다. 입력창의 클립 버튼으로 메시지에 붙인 파일이
                여기에 모입니다.
              </p>
            )}
            <ul
              className="min-h-0 space-y-2 overflow-y-auto scrollbar-hover overscroll-contain pr-1"
              aria-live="polite"
              {...hoverScrollbar}
            >
              {listing.attachments.map((attachment) => (
                <li
                  key={attachment.id}
                  className="flex items-start gap-2 rounded-lg border p-3"
                >
                  <Paperclip className="mt-0.5 size-4 shrink-0 text-muted-foreground" />
                  <div className="min-w-0 flex-1">
                    <p
                      id={`thread-attachment-${attachment.id}`}
                      className="truncate font-medium"
                      title={attachment.fileName}
                    >
                      {attachment.fileName}
                    </p>
                    <p className="mt-1 text-xs text-muted-foreground">
                      {[
                        attachment.size === null
                          ? null
                          : `${Math.ceil(attachment.size / 1024)}KB`,
                        attachment.own
                          ? '내가 보냄'
                          : (senderNames?.get(attachment.senderSubject) ??
                            null),
                        attachment.registered ? '방 문서로 등록됨' : null,
                        attachment.canReadOriginal ? null : '원본 없음',
                      ]
                        .filter(Boolean)
                        .join(' · ')}
                    </p>
                  </div>
                  {(attachment.canReadOriginal || attachment.canRegister) && (
                    <DropdownMenu modal={false}>
                      <DropdownMenuTrigger asChild>
                        <Button
                          type="button"
                          variant="ghost"
                          size="icon"
                          className="size-8 shrink-0 text-muted-foreground"
                          aria-label="첨부 작업"
                          aria-describedby={`thread-attachment-${attachment.id}`}
                        >
                          <MoreHorizontal className="size-4" />
                        </Button>
                      </DropdownMenuTrigger>
                      <DropdownMenuContent align="end">
                        <DropdownMenuItem
                          disabled={busy || !attachment.canReadOriginal}
                          onSelect={() =>
                            void download(attachment.fileName, () =>
                              downloadThreadAttachment(threadId, attachment.id),
                            )
                          }
                        >
                          원본 내려받기
                        </DropdownMenuItem>
                        {attachment.canRegister && (
                          <DropdownMenuItem
                            disabled={busy}
                            onSelect={() =>
                              void mutate(() =>
                                registerThreadAttachment(
                                  threadId,
                                  attachment.id,
                                ),
                              )
                            }
                          >
                            방 문서로 등록
                          </DropdownMenuItem>
                        )}
                      </DropdownMenuContent>
                    </DropdownMenu>
                  )}
                </li>
              ))}
            </ul>
          </>
        )}
      </div>
    </div>
  );

  return (
    <Context.Provider
      value={{
        available,
        listing,
        total,
        pinned,
        busy,
        refresh,
        body,
        sheetOpen,
        setSheetOpen,
        setPanelActive,
      }}
    >
      <GradesContext.Provider value={listing ?? NO_GRADES}>
        {children}
      </GradesContext.Provider>
      <AlertDialog
        open={confirmation !== null}
        onOpenChange={(next) => {
          if (!next && !writing.current) setConfirmation(null);
        }}
      >
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>방 문서를 삭제할까요?</AlertDialogTitle>
            <AlertDialogDescription className="break-all">
              {target ? `"${target.fileName}"을(를) ` : ''}삭제하면 이후
              답변에서 사용할 수 없으며 원본도 정리됩니다.
            </AlertDialogDescription>
          </AlertDialogHeader>
          {error && (
            <p role="alert" className="text-sm text-destructive">
              {error}
            </p>
          )}
          <AlertDialogFooter>
            <AlertDialogCancel disabled={busy}>취소</AlertDialogCancel>
            <AlertDialogAction
              disabled={busy}
              onClick={(event) => {
                // 실패하면 확인창을 남겨 같은 요청으로 다시 시도하게 한다. 성공하면 mutate가 닫는다.
                event.preventDefault();
                if (confirmation) change(confirmation, 'delete');
              }}
            >
              삭제 확인
            </AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>
      {grading && listing && (
        <GradeDialog
          key={grading.id}
          doc={grading}
          names={listing.gradeNames}
          busy={busy}
          error={error}
          onSubmit={(value) => changeGrade(grading.id, value)}
          onClose={() => {
            setGrading(null);
            // 실패한 뒤 닫으면 다시 열 때 옛 등급이 보이지 않게 목록을 바로 다시 읽는다.
            if (error) {
              setError('');
              void refresh().catch(() => {});
            }
          }}
        />
      )}
    </Context.Provider>
  );
}

/** 목록 다시 조회 버튼과 고정 안내. 시트와 패널 머리말에 같이 쓴다. */
function Refresh() {
  const { available, busy, refresh } = useDocuments();
  // 요청 한도(429)에 걸려 있는 동안은 눌러도 또 429라 잠근다. 한도가 풀리면 목록은 저절로 다시 읽힌다(이슈 #442).
  const limited = useRateLimit().readsLimited;
  if (!available) return null;
  return (
    <Button
      type="button"
      variant="ghost"
      size="icon"
      className="size-7"
      aria-label="목록 다시 조회"
      title={
        limited
          ? '요청이 많아 잠시 뒤 다시 조회할 수 있어요. 한도가 풀리면 저절로 다시 불러옵니다.'
          : '목록 다시 조회'
      }
      disabled={busy || limited}
      onClick={() => void refresh().catch(() => {})}
    >
      <RefreshCw className="size-3.5" />
    </Button>
  );
}
const guide = (
  <>
    <Pin className="inline size-3.5 align-[-2px]" /> 고정한 문서 중 처리가 끝난
    문서만 AI 답변에 쓰입니다. 등록만 한 문서는 보관만 됩니다.
  </>
);

/** 좁은 화면용: 헤더 버튼(문서·고정 개수)으로 여는 오른쪽 시트. */
export function ThreadDocumentsButton({ className }: { className?: string }) {
  const { listing, total, pinned, body, sheetOpen, setSheetOpen } =
    useDocuments();
  return (
    <Sheet open={sheetOpen} onOpenChange={setSheetOpen}>
      <SheetTrigger asChild>
        <Button
          type="button"
          variant="outline"
          className={cn('gap-1.5 px-2 md:h-fit', className)}
          aria-label={
            listing ? `방 문서 ${total}개, 고정 ${pinned}개` : '방 문서'
          }
        >
          <FileText className="size-4" />
          {listing && <span className="tabular-nums">{total}</span>}
          {pinned > 0 && (
            <span className="flex items-center gap-0.5 text-xs text-muted-foreground tabular-nums">
              <Pin className="size-3" />
              {pinned}
            </span>
          )}
        </Button>
      </SheetTrigger>
      <SheetContent className="flex w-full flex-col gap-4 sm:max-w-md">
        <SheetHeader className="space-y-1 pr-6 text-left">
          <div className="flex items-center gap-2">
            <SheetTitle>방 문서</SheetTitle>
            <Refresh />
          </div>
          {/* 안내는 방 문서 탭 안에 보인다. 시트 설명은 화면 낭독기용으로만 둔다. */}
          <SheetDescription className="sr-only">
            방 문서·출력·채팅 첨부를 탭으로 나눠 봅니다.
          </SheetDescription>
        </SheetHeader>
        <div className="-mx-6 flex min-h-0 flex-1 flex-col overflow-y-auto px-6 pt-1 pb-2">
          {body}
        </div>
      </SheetContent>
    </Sheet>
  );
}

/** 넓은 화면(md 이상)에서 보이는지 알린다. 보이는 동안만 폴링하고, 열려 있던 시트는 닫는다(본문을 두 곳에 그리지 않게). */
function usePanelActive() {
  const { setPanelActive, setSheetOpen } = useDocuments();
  const wide = useMediaQuery('(min-width: 768px)', {
    initializeWithValue: false,
  });
  useEffect(() => {
    if (!wide) return;
    setPanelActive(true);
    setSheetOpen(false);
    return () => setPanelActive(false);
  }, [wide, setPanelActive, setSheetOpen]);
}

/** 넓은 화면(md 이상)의 오른쪽 방 문서 패널. 1:1 채팅과 협업방이 같이 쓴다. 좁은 화면에서는 숨고 헤더 버튼의 시트가 대신한다. */
export function ThreadDocumentsPanel() {
  const { body } = useDocuments();
  usePanelActive();
  return (
    <aside
      aria-label="방 문서"
      className="hidden w-80 shrink-0 flex-col gap-2 border-l p-4 md:flex"
    >
      <div className="flex items-center gap-1">
        <h2 className="flex-1 text-sm font-semibold">방 문서</h2>
        <Refresh />
      </div>
      <div className="-mx-4 flex min-h-0 flex-1 flex-col overflow-y-auto scrollbar-slim px-4 pt-1 pb-2">
        {body}
      </div>
    </aside>
  );
}
