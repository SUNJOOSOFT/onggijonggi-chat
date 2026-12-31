'use client';

/********************************************************
 파일명 : room-memories.tsx (components/collab)
 설 명 : 방 기억 목록(이슈 #542). 이 방의 답변에 쓰일 수 있는 기억과, 내가 이 방에서 남긴 저장 요청·이의 요청의 결과를 보인다.
 [이 기억이 틀렸어요]는 서버가 정해 준 대로 바로 바꾸거나 이의 요청을 남긴다. [전문가 바꾸기](이슈 #617)는 조직의 관리자와, 승인을
 기다리는 동안 저장한 사람에게만 보인다. 열 때와 바꾼 뒤에만 읽는다.
 *********************************************************/

import { BookMarked } from 'lucide-react';
import {
  type ReactNode,
  useCallback,
  useEffect,
  useId,
  useRef,
  useState,
} from 'react';

import { Source, ownerOf } from '@/components/memory-citations';
import { Count } from '@/components/permissions/agent-instructions-admin';
import {
  ActionDialog,
  CommonNote,
  MarksField,
  ShareNote,
  sameMarks,
} from '@/components/permissions/knowledge-document-dialogs';
import { useResend } from '@/components/permissions/use-resend';
import { Button } from '@/components/ui/button';
import {
  Sheet,
  SheetContent,
  SheetDescription,
  SheetHeader,
  SheetTitle,
  SheetTrigger,
} from '@/components/ui/sheet';
import { Textarea } from '@/components/ui/textarea';
import type { KnowledgeMark } from '@/lib/api/knowledge';
import {
  type MemoryObjection,
  type MemoryRequest,
  type RoomMemories,
  type RoomMemory,
  changeThreadMemoryAgents,
  correctThreadMemory,
  fetchRoomMemories,
  objectToThreadMemory,
} from '@/lib/api/thread-memories';
import { withoutDisguising } from '@/lib/chat/visible-text';
import { shareLabel } from './saved-memories';

/** 서버의 ThreadMemoryService.MAX_FACT_CHARS와 같다. */
const TEXT_LIMIT = 300;
/** 서버가 저장하는 모양(ThreadMemoryService.collapse). 공백만 다른 문장은 같은 문장이다. */
export const oneLine = (text: string) =>
  text.replace(/[\t\n\v\f\r\p{Z}]+/gu, ' ').replace(/^ | $/g, '');
const lengthOf = (text: string) => Array.from(oneLine(text)).length;
/** 서버가 받는 문장이나 이유인가(ThreadMemoryService.clean). */
export const fits = (text: string) =>
  hasWord(text) && lengthOf(text) <= TEXT_LIMIT;
const hasWord = (text: string) => /[\p{L}\p{Nd}]/u.test(text);

export function RoomMemoriesButton({ threadId }: { threadId: string }) {
  return (
    <Sheet>
      <SheetTrigger asChild>
        <Button
          type="button"
          variant="ghost"
          className="h-7 gap-1 px-2 text-xs"
          aria-label="이 방에서 쓰이는 기억"
        >
          <BookMarked className="size-4" />
          <span className="hidden sm:inline">기억</span>
        </Button>
      </SheetTrigger>
      <SheetContent className="flex w-full flex-col gap-4 sm:max-w-md">
        <SheetHeader className="pr-6 text-left">
          <SheetTitle>이 방에서 쓰이는 기억</SheetTitle>
          <SheetDescription>
            AI가 이 방에서 답할 때 참고할 수 있는 사실입니다. 다른 방에서 저장한
            것도 있습니다.
          </SheetDescription>
        </SheetHeader>
        <div className="-mx-6 flex min-h-0 flex-1 flex-col gap-5 overflow-y-auto px-6 pb-2 text-sm">
          <RoomMemoryList key={threadId} threadId={threadId} />
        </div>
      </SheetContent>
    </Sheet>
  );
}

function RoomMemoryList({ threadId }: { threadId: string }) {
  const [list, setList] = useState<RoomMemories | null>(null);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [wrong, setWrong] = useState<RoomMemory | null>(null);
  const [assigning, setAssigning] = useState<Assigned | null>(null);
  const sequence = useRef(0);

  const refresh = useCallback(async () => {
    const request = ++sequence.current;
    try {
      const found = await fetchRoomMemories(threadId);
      if (request !== sequence.current) return;
      setList(found);
      setError('');
    } catch (cause) {
      if (request === sequence.current) setError(messageOf(cause));
    }
  }, [threadId]);
  useEffect(() => {
    void refresh();
    return () => {
      ++sequence.current;
    };
  }, [refresh]);

  return (
    <>
      {error && (
        <div role="alert">
          {error}{' '}
          <Button size="sm" variant="outline" onClick={() => void refresh()}>
            다시 조회
          </Button>
        </div>
      )}
      <output className="empty:hidden">{notice}</output>
      {list === null && !error && <p>불러오는 중…</p>}
      {list?.memories.length === 0 && (
        <p className="text-muted-foreground">
          {list.savable
            ? '아직 이 방에서 쓰이는 기억이 없습니다. AI를 불러 기억해 달라고 하면 저장됩니다.'
            : '이 방에서 쓰이는 기억이 없습니다. 이 방에서는 기억을 남길 수 없습니다.'}
        </p>
      )}
      {list && list.memories.length > 0 && (
        <ul aria-label="쓰이는 기억" className="flex flex-col gap-3">
          {list.memories.map((memory) => (
            <MemoryCard
              key={memory.id}
              threadId={threadId}
              memory={memory}
              onWrong={() => {
                setNotice('');
                setWrong(memory);
              }}
              onAssign={() => {
                setNotice('');
                setAssigning(memory);
              }}
            />
          ))}
        </ul>
      )}
      {list && list.requests.length > 0 && (
        <Mine title="내가 저장을 요청한 기억">
          {list.requests.map((request) => (
            <RequestLine
              key={request.id}
              request={request}
              onAssign={(fact) => {
                setNotice('');
                setAssigning({ ...request, fact });
              }}
            />
          ))}
        </Mine>
      )}
      {list && list.objections.length > 0 && (
        <Mine title="내가 남긴 이의 요청">
          {list.objections.map((objection) => (
            <ObjectionLine key={objection.id} objection={objection} />
          ))}
        </Mine>
      )}
      {wrong && (
        <WrongDialog
          threadId={threadId}
          memory={seenNow(wrong, list)}
          onClose={() => setWrong(null)}
          onSettled={(done) => {
            if (done) {
              setWrong(null);
              setNotice(done);
            }
            void refresh();
          }}
        />
      )}
      {assigning && (
        <AgentsDialog
          threadId={threadId}
          memory={{
            ...assigning,
            agents:
              [...(list?.memories ?? []), ...(list?.requests ?? [])].find(
                ({ id }) => id === assigning.id,
              )?.agents ?? assigning.agents,
          }}
          onClose={() => setAssigning(null)}
          onSettled={(done) => {
            if (done) {
              setAssigning(null);
              setNotice(done);
            }
            void refresh();
          }}
        />
      )}
    </>
  );
}

/** 거절된 뒤 목록을 다시 읽었으면 지금 조직을 보인다. 할 수 있는 일은 창을 연 때의 것이다. */
function seenNow(memory: RoomMemory, list: RoomMemories | null): RoomMemory {
  const now = list?.memories.find(({ id }) => id === memory.id);
  if (!now) return memory;
  const { nodeId, nodeName, revives } = now;
  return { ...memory, nodeId, nodeName, revives };
}

function MemoryCard({
  threadId,
  memory,
  onWrong,
  onAssign,
}: {
  threadId: string;
  memory: RoomMemory;
  onWrong: () => void;
  onAssign: () => void;
}) {
  const [expanded, setExpanded] = useState(false);
  const fact = withoutDisguising(memory.fact);
  return (
    <li className="flex flex-col gap-1 rounded-lg border p-3 [overflow-wrap:anywhere]">
      <p>{fact}</p>
      <p className="text-xs text-muted-foreground">
        {[
          ownerOf(memory.agents),
          withoutDisguising(memory.nodeName),
          `저장일 ${memory.savedOn}`,
          memory.startsOn && `${memory.startsOn}부터 적용`,
          memory.endsOn && `새 기억으로 바뀌어 ${memory.endsOn}부터 쓰지 않음`,
        ]
          .filter(Boolean)
          .join(' · ')}
      </p>
      {expanded && (
        <div className="text-muted-foreground">
          <Source threadId={threadId} memoryId={memory.id} />
        </div>
      )}
      <div className="flex flex-wrap items-center gap-2 pt-1">
        <Button
          size="sm"
          variant="ghost"
          className="h-7 px-2 text-xs"
          aria-expanded={expanded}
          aria-label={`누가 남겼나요: ${fact}`}
          onClick={() => setExpanded((value) => !value)}
        >
          누가 남겼나요
        </Button>
        {memory.objected && (
          <span className="text-xs text-muted-foreground">
            이의 요청이 처리를 기다리고 있어요
          </span>
        )}
        {memory.action && (memory.action !== 'OBJECT' || !memory.objected) && (
          <Button
            size="sm"
            variant="outline"
            className="h-7 px-2 text-xs"
            aria-label={`이 기억이 틀렸어요: ${fact}`}
            onClick={onWrong}
          >
            이 기억이 틀렸어요
          </Button>
        )}
        {memory.action && memory.action !== 'OBJECT' && (
          <AssignButton fact={fact} onAssign={onAssign} />
        )}
      </div>
    </li>
  );
}

const AssignButton = ({
  fact,
  onAssign,
}: { fact: string; onAssign: () => void }) => (
  <Button
    size="sm"
    variant="outline"
    className="h-7 px-2 text-xs"
    aria-label={`전문가 바꾸기: ${fact}`}
    onClick={onAssign}
  >
    전문가 바꾸기
  </Button>
);

function Mine({ title, children }: { title: string; children: ReactNode }) {
  return (
    <section className="flex flex-col gap-2 border-t pt-4">
      <h3 className="font-medium">{title}</h3>
      <ul aria-label={title} className="flex flex-col gap-3">
        {children}
      </ul>
    </section>
  );
}

const PURGED = '완전히 삭제된 기억이에요';
const shown = (text: string | null) =>
  text === null ? PURGED : withoutDisguising(text);

function requestStatus(request: MemoryRequest): string {
  const { status, expiresOn, fact } = request;
  if (fact === null) return '삭제됨';
  if (request.share)
    return [
      shareLabel(request.agents, status),
      status === 'CANDIDATE' && `${expiresOn}까지`,
    ]
      .filter(Boolean)
      .join(' · ');
  switch (status) {
    case 'CANDIDATE':
      return `관리자 승인을 기다려요 · ${expiresOn}까지`;
    case 'CONFIRMED':
      return '승인됐어요';
    case 'REJECTED':
      return '승인되지 않았어요';
    case 'EXPIRED':
      return '승인 기간이 지났어요';
    default:
      return '지금은 쓰지 않는 기억이에요';
  }
}

function RequestLine({
  request,
  onAssign,
}: { request: MemoryRequest; onAssign: (fact: string) => void }) {
  const { fact } = request;
  return (
    <li className="[overflow-wrap:anywhere]">
      <p>{shown(request.fact)}</p>
      <p className="text-xs text-muted-foreground">
        {requestStatus(request)} · {ownerOf(request.agents)} ·{' '}
        {withoutDisguising(request.nodeName)} · 요청일 {request.savedOn}
      </p>
      <Answer text={request.reason} />
      {request.status === 'CANDIDATE' && fact !== null && (
        <div className="pt-1">
          <AssignButton
            fact={withoutDisguising(fact)}
            onAssign={() => onAssign(fact)}
          />
        </div>
      )}
    </li>
  );
}

/** 처리된 뒤 기억이 또 바뀔 수 있어, 지금 쓰이는지는 말하지 않는다. */
const OBJECTION_STATUS: Record<MemoryObjection['status'], string> = {
  OPEN: '관리자가 확인하고 있어요',
  ACCEPTED: '받아들여졌어요',
  REJECTED: '받아들여지지 않았어요',
};

function ObjectionLine({ objection }: { objection: MemoryObjection }) {
  return (
    <li className="[overflow-wrap:anywhere]">
      <p>{shown(objection.fact)}</p>
      <p className="text-xs text-muted-foreground">
        {OBJECTION_STATUS[objection.status]} · 요청일 {objection.savedOn}
      </p>
      <p className="text-xs">
        {objection.reason === null
          ? '내가 적은 글은 완전히 삭제됐어요'
          : `내가 적은 이유: ${withoutDisguising(objection.reason)}`}
      </p>
      {objection.proposed && (
        <p className="text-xs">
          제안한 문장: {withoutDisguising(objection.proposed)}
        </p>
      )}
      <Answer text={objection.answer} />
    </li>
  );
}

const Answer = ({ text }: { text: string | null }) =>
  text && <p className="text-xs">관리자의 답: {withoutDisguising(text)}</p>;

function WrongDialog({
  threadId,
  memory,
  onClose,
  onSettled,
}: {
  threadId: string;
  memory: RoomMemory;
  onClose: () => void;
  /** 바꿨으면 알릴 말을, 거절됐으면 null을 넘긴다. */
  onSettled: (done: string | null) => void;
}) {
  const [replacing, setReplacing] = useState(false);
  const [reason, setReason] = useState('');
  const [fact, setFact] = useState('');
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState('');
  const send = useResend();
  const name = useId();
  const withdraws = memory.action !== 'OBJECT';
  const secret = memory.action === 'WITHDRAW';
  /** 바로 반영한다. 기밀로 다루는 기억의 새 문장은 회사 관리자가 확인한다. */
  const direct = withdraws && !(secret && replacing);
  const writes = !withdraws || replacing;

  async function submit() {
    const text = (writes && oneLine(fact)) || null;
    setBusy(true);
    setFailure('');
    try {
      await send(
        JSON.stringify([direct, memory.nodeId, reason, text]),
        (requestId) =>
          direct
            ? correctThreadMemory(threadId, memory, requestId, text)
            : objectToThreadMemory(
                threadId,
                memory.id,
                requestId,
                oneLine(reason),
                text,
              ),
      );
      onSettled(
        !direct
          ? '이의 요청을 남겼어요. 처리될 때까지 이 기억은 그대로 쓰입니다.'
          : text
            ? '새 문장으로 바꿨어요. 30초쯤 뒤부터 답변에 쓰입니다.'
            : '이 기억을 더 쓰지 않아요.',
      );
    } catch (cause) {
      setFailure(messageOf(cause));
      setBusy(false);
      // 무엇이 달라졌는지 창 뒤의 목록에서 볼 수 있게 한다.
      onSettled(null);
    }
  }

  return (
    <ActionDialog
      title="이 기억이 틀렸어요"
      target={[
        ['기억', withoutDisguising(memory.fact)],
        ['조직', withoutDisguising(memory.nodeName)],
      ]}
      submitLabel={direct ? (replacing ? '바꾸기' : '쓰지 않기') : '보내기'}
      disabled={
        (withdraws &&
          replacing &&
          (!fits(fact) || oneLine(fact) === memory.fact)) ||
        (!direct && (!fits(reason) || (oneLine(fact) !== '' && !fits(fact))))
      }
      busy={busy}
      failure={failure}
      onClose={onClose}
      onSubmit={() => void submit()}
    >
      {withdraws && (
        <fieldset disabled={busy} className="flex flex-col gap-1.5 text-sm">
          <legend className="mb-1">어떻게 할까요?</legend>
          <label className="flex items-center gap-1.5">
            <input
              type="radio"
              name={name}
              checked={!replacing}
              onChange={() => setReplacing(false)}
            />
            더 쓰지 않기
          </label>
          <label className="flex items-center gap-1.5">
            <input
              type="radio"
              name={name}
              checked={replacing}
              disabled={secret && memory.objected}
              onChange={() => {
                setReplacing(true);
                setFact((text) => text || withoutDisguising(memory.fact));
              }}
            />
            맞는 문장으로 바꾸기
          </label>
          {!replacing && memory.revives !== null && (
            <p>
              이 기억이 대체했던 "{withoutDisguising(memory.revives)}"이(가)
              다시 쓰입니다.
            </p>
          )}
          {direct && (
            <p className="text-xs text-muted-foreground">
              이 조직과 하위 조직의 모든 협업방에 바로 적용됩니다.
            </p>
          )}
        </fieldset>
      )}
      {!direct && (
        <>
          <p className="text-sm text-muted-foreground">
            {secret && '보안 등급이 기밀이거나 정해지지 않은 기억이에요. '}회사
            관리자가 확인합니다. 처리될 때까지 이 기억은 그대로 쓰이고, 결과는
            이 목록에서 볼 수 있습니다.
          </p>
          <TextField
            label="틀린 이유"
            value={reason}
            busy={busy}
            onChange={setReason}
          />
        </>
      )}
      {writes && (
        <TextField
          label={withdraws ? '맞는 문장' : '맞는 문장(선택)'}
          value={fact}
          busy={busy}
          onChange={setFact}
        />
      )}
    </ActionDialog>
  );
}

/** 전문가를 바꿀 기억. 쓰이는 기억과 승인을 기다리는 내 요청이 함께 쓴다. */
interface Assigned {
  id: string;
  fact: string;
  nodeName: string;
  agents: KnowledgeMark[];
  status: string;
  replaces?: boolean;
  /** 함께 쓰기 요청이면 agents는 지금 쓰는 전문가가 아니라 더할 전문가다. */
  share?: boolean;
}

function AgentsDialog({
  threadId,
  memory,
  onClose,
  onSettled,
}: {
  threadId: string;
  /** agents는 지금 목록의 것이다. 거절되면 다시 읽은 것과 견준다. */
  memory: Assigned;
  onClose: () => void;
  onSettled: (done: string | null) => void;
}) {
  const [marks, setMarks] = useState<KnowledgeMark[]>(memory.agents);
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState('');
  const send = useResend();
  const same = sameMarks(marks, memory.agents);

  async function submit() {
    setBusy(true);
    setFailure('');
    try {
      await send(JSON.stringify([memory.agents, marks]), (requestId) =>
        changeThreadMemoryAgents(
          threadId,
          memory.id,
          requestId,
          memory.agents,
          marks,
        ),
      );
      onSettled(
        memory.status === 'CANDIDATE'
          ? '전문가를 바꿨어요. 관리자가 승인하면 쓰입니다.'
          : '전문가를 바꿨어요. 다음 답변부터 쓰입니다.',
      );
    } catch (cause) {
      setFailure(messageOf(cause));
      setBusy(false);
      onSettled(null);
    }
  }

  return (
    <ActionDialog
      title="전문가 바꾸기"
      target={[
        ['기억', withoutDisguising(memory.fact)],
        ['조직', withoutDisguising(memory.nodeName)],
        [memory.share ? '더할 전문가' : '지금 전문가', ownerOf(memory.agents)],
      ]}
      submitLabel="바꾸기"
      disabled={marks.length === 0 || same}
      busy={busy}
      failure={failure}
      onClose={onClose}
      onSubmit={() => void submit()}
    >
      <MarksField marks={marks} busy={busy} commonAlone onChange={setMarks} />
      {!same && <CommonNote marks={marks} />}
      {memory.share && <ShareNote />}
      {memory.replaces && (
        <p className="text-sm text-muted-foreground">
          승인되면 이전 기억을 대체해요. 이전 기억을 쓰던 전문가는 그대로 함께
          씁니다.
        </p>
      )}
    </ActionDialog>
  );
}

/** 기억의 문장이나 이유를 적는 칸. 서버가 줄바꿈을 빈칸으로 바꿔 한 줄로 저장한다. */
export function TextField({
  label,
  describedBy,
  value,
  busy,
  onChange,
}: {
  label: string;
  /** 같은 칸이 여럿일 때 무엇의 것인지 알려 주는 글의 id. */
  describedBy?: string;
  value: string;
  busy: boolean;
  onChange: (value: string) => void;
}) {
  const id = useId();
  return (
    <div className="flex flex-col gap-1 text-sm">
      <div className="flex justify-between gap-2">
        <label htmlFor={id}>{label}</label>
        <span className="text-xs">
          <Count length={lengthOf(value)} limit={TEXT_LIMIT} />
        </span>
      </div>
      <Textarea
        id={id}
        aria-describedby={describedBy}
        value={value}
        disabled={busy}
        onChange={(event) => onChange(event.target.value)}
      />
      {oneLine(value) !== '' && !hasWord(value) && (
        <p className="text-xs text-destructive">
          글자나 숫자가 하나는 있어야 합니다.
        </p>
      )}
    </div>
  );
}

const messageOf = (cause: unknown) =>
  cause instanceof Error ? cause.message : '잠시 후 다시 시도해 주세요.';
