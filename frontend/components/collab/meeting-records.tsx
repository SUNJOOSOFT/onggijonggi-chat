'use client';

/********************************************************
 파일명 : meeting-records.tsx (components/collab)
 설 명 : 방 위쪽의 [회의 기록](이슈 #620). 이 방에서 남긴 기록을 회의마다 보이고, 고치기 창을 열거나 안건을 닫고 기록을 지운다. 열 때와 바뀐
 뒤에만 읽는다.
 *********************************************************/

import { ClipboardList } from 'lucide-react';
import { useCallback, useEffect, useRef, useState } from 'react';

import { ActionDialog } from '@/components/permissions/knowledge-document-dialogs';
import { Button } from '@/components/ui/button';
import {
  Sheet,
  SheetContent,
  SheetDescription,
  SheetHeader,
  SheetTitle,
} from '@/components/ui/sheet';
import {
  type Meeting,
  MeetingError,
  type MeetingLine,
  deleteMeeting,
  listMeetings,
  saveMeeting,
} from '@/lib/api/meetings';
import { formatShortDay } from '@/lib/chat/message-time';
import { withoutDisguising } from '@/lib/chat/visible-text';
import { closingOf } from './meeting-form';
import {
  LineText,
  Note,
  SmallButton,
  expertsText,
  laterText,
  previousText,
  rangeLabel,
} from './meeting-lines';
import type { useMeetings } from './use-meetings';

interface Props {
  threadId: string;
  /** 잠기거나 보관된 방이면 false. 보기만 한다. */
  writable: boolean;
  meetings: ReturnType<typeof useMeetings>;
}

export function MeetingRecordsButton(props: Props) {
  const { records, showRecords } = props.meetings;
  return (
    <>
      <Button
        type="button"
        variant="ghost"
        className="h-7 gap-1 px-2 text-xs"
        aria-label="이 방의 회의 기록"
        aria-haspopup="dialog"
        onClick={() => showRecords()}
      >
        <ClipboardList className="size-4" />
        <span className="hidden sm:inline">회의 기록</span>
      </Button>
      {records && <RecordsSheet {...props} focus={records.focus} />}
    </>
  );
}

const cardOf = (id: string) => document.getElementById(`meeting-${id}`);
const messageOf = (cause: unknown) =>
  cause instanceof Error ? cause.message : '잠시 후 다시 시도해 주세요.';
/** 서버가 분명히 거절한 것이 아니면 됐는지 모른다. 다시 하라고 하면 된 것을 되돌릴 수 있다. */
const failureOf = (cause: unknown) =>
  cause instanceof MeetingError && cause.status < 500
    ? cause.message
    : '응답을 받지 못했어요. 지금 기록을 확인해 주세요.';
const NO_LINES = '이 회의 기록에는 따로 남은 줄이 없어요.';

function RecordsSheet({
  threadId,
  writable,
  meetings,
  focus,
}: Props & { focus: string | null }) {
  const { listed, revision } = meetings;
  const [list, setList] = useState<Meeting[] | null>(null);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [failure, setFailure] = useState('');
  const [busy, setBusy] = useState(false);
  const [removingId, setRemovingId] = useState<string | null>(null);
  // 위쪽 버튼이나 답변의 버튼으로 연다. 닫으면 그 버튼으로 돌아간다.
  const [opener] = useState(() => document.activeElement as HTMLElement | null);
  const sequence = useRef(0);
  const sought = useRef(focus === null);
  const removed = useRef(false);

  const refresh = useCallback(async () => {
    const request = ++sequence.current;
    try {
      const found = await listMeetings(threadId);
      if (request !== sequence.current) return;
      setList(found);
      setError('');
      listed(found);
    } catch (cause) {
      if (request === sequence.current) setError(messageOf(cause));
    }
  }, [threadId, listed]);
  // biome-ignore lint/correctness/useExhaustiveDependencies: 창에서 기록이 바뀌면(revision) 다시 읽는다
  useEffect(() => {
    void refresh();
    return () => {
      ++sequence.current;
    };
  }, [refresh, revision]);

  useEffect(() => {
    if (!list || sought.current || focus === null) return;
    const card = cardOf(focus);
    // 목록에 없던 기록은 창에서 줄을 더하면 나타난다. 그때 찾아간다.
    sought.current = card !== null;
    card?.focus();
  }, [list, focus]);
  const missing =
    focus !== null && list !== null && !list.some(({ id }) => id === focus);

  function edit(meetingId: string) {
    if (busy) return;
    setNotice('');
    setFailure('');
    meetings.open({ meetingId });
  }

  /** 바꾸고 다시 읽는다. 거절됐거나 답을 못 받았어도 지금 기록을 보인다. */
  async function change(action: () => Promise<unknown>, done: string) {
    if (busy) return;
    ++sequence.current;
    setBusy(true);
    setNotice('');
    setFailure('');
    try {
      await action();
      setNotice(done);
    } catch (cause) {
      setFailure(failureOf(cause));
    }
    await refresh();
    setBusy(false);
  }

  // 그사이 고쳤으면 다시 읽은 version으로 지우고, 남이 먼저 지웠으면 창을 닫는다.
  const removing = list?.find(
    ({ id, status }) => id === removingId && status === 'SAVED',
  );
  return (
    <Sheet
      open
      onOpenChange={(open) => {
        if (!open) meetings.hideRecords();
      }}
    >
      <SheetContent
        className="flex w-full flex-col gap-4 sm:max-w-md"
        onCloseAutoFocus={(event) => {
          event.preventDefault();
          opener?.focus();
        }}
      >
        <SheetHeader className="pr-6 text-left">
          <SheetTitle>이 방의 회의 기록</SheetTitle>
          <SheetDescription>
            회의록에서 남긴 안건이에요. 이 방의 답변에 쓰여요.
          </SheetDescription>
        </SheetHeader>
        {!writable && (
          <p className="text-sm">잠기거나 보관된 방이라 보기만 할 수 있어요.</p>
        )}
        <output className="text-sm font-medium empty:hidden">
          {notice || (busy ? '바꾸는 중…' : missing ? NO_LINES : '')}
        </output>
        {missing && writable && (
          <SmallButton
            className="self-start"
            aria-label="이 회의 기록 고치기"
            aria-disabled={busy}
            onClick={() => edit(focus)}
          >
            고치기
          </SmallButton>
        )}
        {failure && !removing && (
          <p role="alert" className="text-sm text-destructive">
            {failure}
          </p>
        )}
        {error && (
          <div role="alert" className="text-sm">
            {error}{' '}
            <SmallButton onClick={() => void refresh()}>다시 조회</SmallButton>
          </div>
        )}
        <div className="-mx-6 flex min-h-0 flex-1 flex-col gap-3 overflow-y-auto px-6 pb-2 text-sm">
          {list === null && !error && <p>불러오는 중…</p>}
          {list?.length === 0 && (
            <p className="text-muted-foreground">
              아직 남긴 회의 기록이 없어요. 회의록을 부탁하면 남길 수 있어요.
            </p>
          )}
          {list?.map((meeting) => (
            <RecordCard
              key={meeting.id}
              meeting={meeting}
              writable={writable}
              busy={busy}
              onEdit={() => edit(meeting.id)}
              onRemove={() => {
                if (busy) return;
                removed.current = false;
                setNotice('');
                setFailure('');
                setRemovingId(meeting.id);
              }}
              onClosing={(line, closed) =>
                void change(
                  () =>
                    saveMeeting(
                      threadId,
                      meeting.id,
                      closingOf(meeting, line.id, closed),
                    ),
                  closed
                    ? '안건을 닫았어요. 더 이야기하지 않는 것으로 봐요.'
                    : '안건을 다시 열었어요.',
                )
              }
            />
          ))}
        </div>
        {removing && (
          <ActionDialog
            title="회의 기록 지우기"
            target={[
              ['회의', rangeLabel(removing)],
              ...(removing.savedBy
                ? [
                    ['남긴 사람', withoutDisguising(removing.savedBy)] as [
                      string,
                      string,
                    ],
                  ]
                : []),
            ]}
            submitLabel="지우기"
            destructive
            busy={busy}
            failure={failure}
            onClose={() => {
              setFailure('');
              setRemovingId(null);
            }}
            onSubmit={() =>
              void change(async () => {
                await deleteMeeting(threadId, removing.id, removing.version);
                removed.current = true;
                setRemovingId(null);
              }, '회의 기록을 지웠어요.')
            }
            // 지우면 연 버튼도 사라진다.
            returnTo={(button) =>
              removed.current || !button?.isConnected
                ? cardOf(removing.id)
                : button
            }
          >
            <p className="text-sm">
              글이 지워지고 되돌릴 수 없어요. 누가 남기고 지웠는지만 남아요.
            </p>
            {removing.lines.some(
              ({ previous }) => previous && previous.relation !== 'REOPENED',
            ) && (
              <p className="text-sm">
                이 기록이 바꾼 지난 안건은 다시 쓰일 수 있어요.
              </p>
            )}
          </ActionDialog>
        )}
      </SheetContent>
    </Sheet>
  );
}

/** 김서연 대리 님이 12-29에 남김. 이름을 모르면 날만 보인다. */
const did = (by: string | null, at: string | null, what: string) =>
  at &&
  `${by === null ? '' : `${withoutDisguising(by)} 님이 `}${formatShortDay(at)}에 ${what}`;

function RecordCard({
  meeting,
  writable,
  busy,
  onEdit,
  onRemove,
  onClosing,
}: {
  meeting: Meeting;
  writable: boolean;
  /** 바꾸는 중이면 누를 수 없다. 누른 버튼이 초점을 잃지 않게 disabled는 쓰지 않는다. */
  busy: boolean;
  onEdit: () => void;
  onRemove: () => void;
  onClosing: (line: MeetingLine, closed: boolean) => void;
}) {
  const gone = meeting.status === 'DELETED';
  const range = rangeLabel(meeting);
  const topics = [...new Set(meeting.lines.map(({ topic }) => topic))];
  return (
    <section
      id={`meeting-${meeting.id}`}
      aria-label={range}
      tabIndex={-1}
      className="flex min-w-0 flex-col gap-3 rounded-lg border p-3 [overflow-wrap:anywhere] focus:outline-none focus:ring-2 focus:ring-inset focus:ring-ring"
    >
      <div>
        <h3 className="font-medium">{range}</h3>
        <Note>
          {[
            did(meeting.savedBy, meeting.savedAt, '남김'),
            !gone && did(meeting.updatedBy, meeting.updatedAt, '고침'),
          ]
            .filter(Boolean)
            .join(' · ')}
        </Note>
        {gone && (
          <p>{did(meeting.deletedBy, meeting.deletedAt, '지웠어요.')}</p>
        )}
      </div>
      {!gone && topics.length === 0 && <Note>{NO_LINES}</Note>}
      {topics.map((topic) => (
        <div key={topic} className="flex min-w-0 flex-col gap-2">
          <h4 className="font-medium">{withoutDisguising(topic)}</h4>
          <ul className="flex min-w-0 flex-col gap-3">
            {meeting.lines
              .filter((line) => line.topic === topic)
              .map((line) => (
                <RecordLine
                  key={line.id}
                  line={line}
                  busy={busy}
                  onClosing={writable ? onClosing : null}
                />
              ))}
          </ul>
        </div>
      ))}
      {writable && !gone && (
        <div className="flex flex-wrap gap-2">
          <SmallButton
            aria-disabled={busy}
            aria-label={`고치기: ${range}`}
            onClick={onEdit}
          >
            고치기
          </SmallButton>
          {meeting.deletable && (
            <SmallButton
              aria-disabled={busy}
              aria-label={`지우기: ${range}`}
              onClick={onRemove}
            >
              지우기
            </SmallButton>
          )}
        </div>
      )}
    </section>
  );
}

function RecordLine({
  line,
  busy,
  onClosing,
}: {
  line: MeetingLine;
  busy: boolean;
  onClosing: ((line: MeetingLine, closed: boolean) => void) | null;
}) {
  const { closed } = line;
  const label = closed ? '다시 열기' : '안건 닫기';
  const states = [
    expertsText(line.agents),
    line.written && '직접 씀',
    previousText(line.previous, line.kind),
    laterText(line.later),
    closed && did(closed.by, closed.at, '닫음'),
  ].filter(Boolean);
  return (
    <li className="flex min-w-0 flex-col items-start gap-1">
      <LineText line={line} />
      <Note>{states.join(' · ')}</Note>
      {/* 닫으면 current가 false로 온다. 같은 버튼이 글만 바뀌어 초점을 잃지 않는다. */}
      {onClosing && (closed || (line.kind === 'OPEN' && line.current)) && (
        <SmallButton
          aria-disabled={busy}
          aria-label={`${label}: ${withoutDisguising(line.text)}`}
          onClick={() => onClosing(line, !closed)}
        >
          {label}
        </SmallButton>
      )}
    </li>
  );
}
