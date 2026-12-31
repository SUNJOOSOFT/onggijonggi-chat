'use client';

/********************************************************
 파일명 : meeting-dialog.tsx (components/collab)
 설 명 : 회의 기록 창(이슈 #620). 회의록 답변의 초안을 고쳐 남기거나, 남긴 기록을 고친다. 그사이 남이 바꿨거나 응답을 잃었으면 지금 기록을
 읽어 가르고, 쓰던 글은 묻지 않고 버리지 않는다.
 *********************************************************/

import { Check } from 'lucide-react';
import { useCallback, useEffect, useRef, useState } from 'react';
import { toast } from 'sonner';

import { usePoll } from '@/components/permissions/use-knowledge-list';
import {
  AlertDialog,
  AlertDialogCancel,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogTitle,
} from '@/components/ui/alert-dialog';
import { Button } from '@/components/ui/button';
import {
  type Meeting,
  type MeetingDraftLine,
  MeetingError,
  type MeetingLineRef,
  type MeetingSave,
  listMeetings,
  readMeeting,
  redraftMeeting,
  saveMeeting,
  startMeeting,
} from '@/lib/api/meetings';
import type { MeetingRef } from '@/lib/api/thread-history';
import { withoutDisguising } from '@/lib/chat/visible-text';
import {
  EMPTY_FORM,
  type FormTopic,
  type KeptLine,
  type MeetingForm,
  draftForm,
  isChanged,
  isSaved,
  keptLines,
  moreKept,
  newTopic,
  placeOf,
  placed,
  problemOf,
  replacementOf,
  saveOf,
  savedForm,
  unchosen,
  withLine,
  withTopic,
  writtenLine,
} from './meeting-form';
import {
  ExpertsField,
  LineEditor,
  LineText,
  ShortField,
  SmallButton,
  expertsText,
  rangeLabel,
} from './meeting-lines';
import { MemoryTaskCard } from './meeting-memory';
import {
  type MemoryTask,
  memoryLabel,
  moreTasks,
  tasksOf,
} from './meeting-tasks';
import type { MeetingTarget } from './use-meetings';

const POLL_MS = 3000;
const LEAVE_QUESTION =
  '남기지 않은 글이 있어요. 닫으면 쓰던 글은 사라져요. 닫을까요?';
const GONE =
  '이 회의 기록을 볼 수 없어요. 방에서 나갔거나 방이 지워졌을 수 있어요.';

/** 회의록 답변 아래의 버튼. 남긴 뒤에도 같은 버튼이라 초점을 잃지 않는다. */
export function MeetingButton({
  saved,
  onOpen,
}: {
  saved: boolean;
  onOpen: () => void;
}) {
  return (
    <div className="mt-1 flex flex-wrap items-center gap-2">
      <SmallButton onClick={onOpen}>
        {saved && <Check aria-hidden="true" className="mr-1 size-3.5" />}
        {saved ? '회의 기록으로 남김' : '이 회의 기억하기'}
      </SmallButton>
      {!saved && (
        <span className="text-xs text-muted-foreground">
          누르면 다음 회의에서도 이어서 이야기할 수 있어요.
        </span>
      )}
    </div>
  );
}

interface View {
  /** 서버가 준 마지막 것. */
  meeting: Meeting | null;
  form: MeetingForm;
  /** 그사이 바뀐 기록에 얹지 못한 내 글. */
  kept: KeptLine[];
}

/** 지금 기록으로 바꾼다. 내가 바꾼 것은 폼에 얹고, 얹을 수 없는 글은 따로 둔다. */
function viewOf({ form, kept }: View, now: Meeting): View {
  return {
    meeting: now,
    form:
      now.status === 'SAVED'
        ? savedForm(now)
        : now.status === 'DRAFTED'
          ? draftForm(now, form)
          : now.status === 'DELETED'
            ? EMPTY_FORM
            : form,
    kept: moreKept(kept, keptLines(form, now)),
  };
}

const by = (name: string | null) =>
  name === null ? '다른 사람이' : `${withoutDisguising(name)} 님이`;
const isGone = (cause: unknown) =>
  cause instanceof MeetingError && cause.status === 404;
const messageOf = (cause: unknown) =>
  cause instanceof Error ? cause.message : '잠시 후 다시 시도해 주세요.';
const refOf = ({ id, status }: Meeting): MeetingRef | null =>
  status === 'DELETED' ? null : { id, status };

export function MeetingDialog({
  threadId,
  target,
  onChanged,
  onClose,
}: {
  threadId: string;
  target: MeetingTarget;
  /** 이 답변의 기록이 남았거나 지워진 것을 알게 됐다. useCallback으로 넘긴다. */
  onChanged: (answerId: string, ref: MeetingRef | null) => void;
  onClose: () => void;
}) {
  const [view, setView] = useState<View>({
    meeting: null,
    form: EMPTY_FORM,
    kept: [],
  });
  const { meeting, form, kept } = view;
  const [edited, setEdited] = useState(false);
  const [notice, setNotice] = useState('');
  const [failure, setFailure] = useState('');
  const [openFailure, setOpenFailure] = useState('');
  const [pollFailure, setPollFailure] = useState('');
  const [busy, setBusy] = useState(false);
  const [focusOn, setFocusOn] = useState<{ at: string } | null>(null);
  /** 남긴 뒤 기억을 두고 물을 것. asking이면 창이 이것만 보인다. */
  const [tasks, setTasks] = useState<MemoryTask[]>([]);
  const [asking, setAsking] = useState<string | null>(null);
  /** 마지막으로 남기기 직전에 읽은 방의 기록. 읽지 못했으면 null이다. */
  const listed = useRef<Meeting[] | null>(null);
  const title = useRef<HTMLHeadingElement>(null);
  // 겹침 알림은 긴 창의 맨 위에 있어, 남기기를 누른 자리에서는 보이지 않는다. 늘 때마다 그리로 간다.
  const [alerted, setAlerted] = useState(0);
  const noticeAt = useRef<HTMLOutputElement>(null);
  const fields = useRef<HTMLFieldSetElement>(null);
  const [opener] = useState(() => document.activeElement as HTMLElement | null);
  const sequence = useRef(0);
  const reading = useRef(false);
  const id = 'meetingId' in target ? target.meetingId : null;
  const answerId = 'answerId' in target ? target.answerId : null;

  const show = useCallback(
    (now: Meeting, say: string) => {
      setView((before) => viewOf(before, now));
      setNotice(say);
      if (now.status === 'SAVED' || now.status === 'DELETED') {
        // 폼은 이제 남의 기록이다. 내 글은 kept에 있다.
        setEdited(false);
        onChanged(now.answerId, refOf(now));
      }
    },
    [onChanged],
  );

  const open = useCallback(async () => {
    const request = ++sequence.current;
    setOpenFailure('');
    try {
      const now = await (answerId === null
        ? readMeeting(threadId, id as string)
        : startMeeting(threadId, answerId));
      if (request !== sequence.current) return;
      show(
        now,
        now.status === 'DELETED'
          ? deletedNotice(now)
          : answerId !== null && now.status === 'SAVED'
            ? `${by(now.savedBy)} 이미 남긴 기록이에요. 여기서 고칠 수 있어요.`
            : '',
      );
    } catch (cause) {
      if (request === sequence.current) setOpenFailure(messageOf(cause));
    }
  }, [threadId, id, answerId, show]);
  useEffect(() => {
    void open();
    return () => {
      ++sequence.current;
    };
  }, [open]);

  const drafting = meeting?.status === 'DRAFTING';
  const meetingId = meeting?.id;
  usePoll(
    drafting,
    useCallback(() => !reading.current, []),
    useCallback(async () => {
      if (meetingId === undefined) return;
      const request = ++sequence.current;
      reading.current = true;
      try {
        const now = await readMeeting(threadId, meetingId);
        if (request !== sequence.current) return;
        setPollFailure('');
        show(now, arrivedNotice(now));
      } catch (cause) {
        if (request === sequence.current)
          setPollFailure(
            isGone(cause)
              ? GONE
              : '지금 상태를 확인하지 못했어요. 저절로 다시 확인해요.',
          );
      } finally {
        reading.current = false;
      }
    }, [threadId, meetingId, show]),
    POLL_MS,
  );

  const dirty = edited || kept.length > 0;
  useEffect(() => {
    if (!dirty) return;
    const ask = (event: BeforeUnloadEvent) => event.preventDefault();
    window.addEventListener('beforeunload', ask);
    return () => window.removeEventListener('beforeunload', ask);
  }, [dirty]);

  useEffect(() => {
    if (focusOn)
      document
        .getElementById(focusOn.at)
        ?.querySelector<HTMLElement>('textarea, input')
        ?.focus();
  }, [focusOn]);
  useEffect(() => {
    if (alerted > 0) noticeAt.current?.focus();
  }, [alerted]);

  useEffect(() => {
    if (asking !== null) title.current?.focus();
  }, [asking]);

  function change(next: MeetingForm) {
    setView({ ...view, form: next });
    setEdited(true);
  }

  function close() {
    if (busy || (dirty && !window.confirm(LEAVE_QUESTION))) return;
    // 남긴 뒤에 옮기던 글을 두고 닫아도, 기억을 두고 물을 것은 묻는다.
    const left =
      asking === null && meeting
        ? moreTasks(tasks, [], meeting, listed.current)
        : [];
    if (meeting && left.length > 0) ask(left, '기억으로 보내기', meeting);
    else onClose();
  }

  /** 창을 기억을 묻는 화면으로 바꾼다. 여기서부터는 버릴 글이 없다. */
  function ask(next: MemoryTask[], heading: string, now: Meeting) {
    setTasks(next);
    setAsking(heading);
    setView({ meeting: now, form: EMPTY_FORM, kept: [] });
    setEdited(false);
    setNotice('');
    setFailure('');
  }

  /** 뺀 줄이나 지난 결정을 창을 연 사이 다른 사람이 기억으로 보냈을 수 있다. 읽지 못해도 남기기를 막지 않는다. */
  const lookAround = async () => {
    listed.current = await listMeetings(threadId).catch(() => null);
  };
  const nextTasks = (before: Meeting, now: Meeting) =>
    moreTasks(
      tasks,
      tasksOf(before, form, now, listed.current),
      now,
      listed.current,
    );

  function finish(before: Meeting, now: Meeting) {
    onChanged(now.answerId, refOf(now));
    const done =
      before.status === 'SAVED'
        ? '고친 것을 남겼어요'
        : '회의 기록으로 남겼어요';
    const next = nextTasks(before, now);
    if (kept.length === 0) {
      if (next.length > 0) ask(next, done, now);
      else {
        toast.success(`${done}.`);
        onClose();
      }
      return;
    }
    setTasks(next);
    setView({ meeting: now, form: savedForm(now), kept });
    setEdited(false);
    setNotice(
      `남겼어요. 아직 옮기지 않은 글이 아래에 있어요.${next.length > 0 ? ' 기억은 이 글을 옮기거나 창을 닫을 때 물어봐요.' : ''}`,
    );
    setAlerted((times) => times + 1);
  }

  async function save(before: Meeting) {
    const problem = problemOf(before, form);
    setFailure(problem?.message ?? '');
    setNotice('');
    if (problem) {
      const topic = form.topics.find(({ lines }) =>
        lines.some((line) => line.id === problem.line),
      );
      const line = topic?.lines.find((each) => each.id === problem.line);
      if (topic && line)
        setView({
          ...view,
          form: withTopic(form, withLine(topic, { ...line, open: true })),
        });
      if (problem.at) setFocusOn({ at: problem.at });
      return;
    }
    // 덜 채운 날짜는 브라우저가 빈 값으로 주어 폼만 봐서는 모른다.
    const date = fields.current?.querySelector<HTMLElement>(
      'input[type="date"]:invalid',
    );
    if (date) {
      setFailure('날짜를 끝까지 적어 주세요.');
      date.focus();
      return;
    }
    // 바뀐 것이 없는데 보내면 고친 사람만 바뀌고 다른 사람이 연 창이 옛것이 된다.
    if (before.status === 'SAVED' && !isChanged(before, form)) {
      if (kept.length > 0 && !window.confirm(LEAVE_QUESTION)) return;
      const picked = form.topics.some(({ lines }) =>
        lines.some(({ remember }) => remember),
      );
      if (picked || tasks.length > 0) {
        setBusy(true);
        await lookAround();
        setBusy(false);
      }
      const next = nextTasks(before, before);
      if (next.length > 0) ask(next, '기억으로 보내기', before);
      else onClose();
      return;
    }
    const sent = saveOf(before, form);
    ++sequence.current;
    setBusy(true);
    try {
      await lookAround();
      finish(before, await saveMeeting(threadId, before.id, sent));
    } catch (cause) {
      if (isGone(cause)) setFailure(GONE);
      else if (isRefusal(cause)) setFailure(messageOf(cause));
      else await look(before, sent, cause);
    } finally {
      setBusy(false);
    }
  }

  /** 남았는지 모르거나 그사이 바뀌었다. 저절로 다시 보내지 않고, 지금 기록을 읽어 가른다. */
  async function look(before: Meeting, sent: MeetingSave, cause: unknown) {
    let now: Meeting;
    try {
      now = await readMeeting(threadId, before.id);
    } catch (reason) {
      setFailure(
        isGone(reason)
          ? GONE
          : '남았는지 확인하지 못했어요. 잠시 뒤 [남기기]를 다시 눌러 주세요.',
      );
      return;
    }
    if (isSaved(sent, now)) {
      finish(before, now);
      return;
    }
    const conflict = cause instanceof MeetingError && cause.status === 409;
    // 남긴 기록을 고칠 때는 방의 다른 기록이 바뀌어도 걸리지 않으므로 basis를 보지 않는다.
    const still =
      now.version === before.version &&
      now.status === before.status &&
      (now.status === 'SAVED' || now.basis === before.basis);
    if (still && !conflict) setFailure(messageOf(cause));
    else {
      show(now, conflictNotice(before, now, form));
      setAlerted((times) => times + 1);
    }
  }

  async function redraft(before: Meeting) {
    ++sequence.current;
    setBusy(true);
    setFailure('');
    setNotice('');
    try {
      show(await redraftMeeting(threadId, before.id), '');
    } catch (cause) {
      try {
        // 다른 사람이 먼저 눌렀거나 응답을 잃었다.
        const now = await readMeeting(threadId, before.id);
        if (now.status === 'FAILED') setFailure(messageOf(cause));
        else show(now, arrivedNotice(now));
      } catch {
        setFailure(messageOf(cause));
      }
    } finally {
      setBusy(false);
    }
  }

  function addTopic() {
    const topic = newTopic('', null, [writtenLine()]);
    change({ ...form, topics: [...form.topics, topic] });
    setFocusOn({ at: `${topic.id}:topic` });
  }

  /** 쓰던 글을 폼에 넣고 그 자리로 간다. 누른 버튼은 글과 함께 없어진다. */
  function place(now: Meeting, each: KeptLine) {
    const next = placed(form, now, each);
    const known = new Set(
      form.topics.flatMap(({ lines }) => lines.map(({ id }) => id)),
    );
    const at =
      placeOf(each, now) ??
      next.topics.flatMap(({ lines }) => lines).find(({ id }) => !known.has(id))
        ?.id;
    setView({
      meeting: now,
      form: next,
      kept: kept.filter((other) => other !== each),
    });
    setEdited(true);
    setFocusOn({
      at: at && next.replaced[at] ? `${at}:saved` : `${at}:text`,
    });
  }

  const editable =
    asking === null &&
    meeting !== null &&
    ['DRAFTED', 'FAILED', 'SAVED'].includes(meeting.status);
  const left = unchosen(form);
  return (
    <AlertDialog
      open
      onOpenChange={(opened) => {
        if (!opened) close();
      }}
    >
      <AlertDialogContent
        className="max-h-[90dvh] overflow-y-auto"
        onCloseAutoFocus={(event) => {
          event.preventDefault();
          opener?.focus();
        }}
      >
        <AlertDialogHeader className="min-w-0 text-left">
          <AlertDialogTitle
            ref={title}
            tabIndex={-1}
            className="focus:outline-none"
          >
            {asking ??
              ((meeting ? meeting.status === 'SAVED' : id !== null)
                ? '회의 기록 고치기'
                : '이 회의 기억하기')}
          </AlertDialogTitle>
          <AlertDialogDescription className="[overflow-wrap:anywhere]">
            {asking !== null
              ? '기억은 저절로 생기거나 바뀌지 않아요. 하나씩 확인하고 보내 주세요. 다른 방의 답변에도 쓰이고, 관리자 승인이 필요할 수 있어요.'
              : meeting
                ? `${rangeLabel(meeting)} · 메시지 ${meeting.range.messages}개`
                : '회의록이 읽은 대화를 정리해 남겨요.'}
          </AlertDialogDescription>
        </AlertDialogHeader>
        <output
          ref={noticeAt}
          tabIndex={-1}
          className="min-w-0 rounded-sm text-sm font-medium empty:hidden focus:outline-none focus:ring-2 focus:ring-ring [overflow-wrap:anywhere]"
        >
          {notice || (drafting ? '회의를 정리하고 있어요.' : '')}
        </output>
        {meeting === null &&
          (openFailure ? (
            <div role="alert" className="min-w-0 text-sm">
              <p>회의 기록을 열지 못했어요. {openFailure}</p>
              <SmallButton onClick={() => void open()}>다시 조회</SmallButton>
            </div>
          ) : (
            <p className="text-sm">불러오는 중…</p>
          ))}
        {drafting && (
          <div className="min-w-0 text-sm text-muted-foreground">
            <p>
              {meeting.progress?.total
                ? `${meeting.progress.total}개 중 ${meeting.progress.done}개를 읽었어요.`
                : '차례를 기다리는 중이에요.'}
            </p>
            <p>창을 닫아도 계속 만들어요. 다시 열면 이어서 볼 수 있어요.</p>
            {form.topics.length > 0 && (
              <p className="text-foreground">
                직접 쓴 글은 그대로 있어요. 초안이 나오면 함께 보여요.
              </p>
            )}
            <p role="status">{pollFailure}</p>
          </div>
        )}
        {asking !== null && meeting && (
          <div className="flex min-w-0 flex-col gap-3">
            {tasks.map((task) => (
              <MemoryTaskCard
                key={task.lineId}
                threadId={threadId}
                task={task}
                onChanged={() => onChanged(meeting.answerId, refOf(meeting))}
              />
            ))}
            {tasks.some(({ line }) => line !== null) && (
              <p className="text-xs text-muted-foreground">
                보내지 않은 것은 방 위쪽 [회의 기록]에서 나중에 보낼 수 있어요.
              </p>
            )}
            {tasks.some(({ line }) => line === null) && (
              <p className="text-xs text-muted-foreground">
                여기서 취소하지 않은 기억은 방 위쪽 [기억]에서 볼 수 있어요.
              </p>
            )}
          </div>
        )}
        {editable && (
          <fieldset
            ref={fields}
            disabled={busy}
            className="flex min-w-0 flex-col gap-4"
            aria-label="회의 기록의 안건"
          >
            <MeetingNotes meeting={meeting} form={form} />
            {meeting.status === 'FAILED' && (
              <div className="flex flex-col items-start gap-2 text-sm">
                <p role="alert">
                  초안을 만들지 못했어요. 다시 만들거나 직접 쓸 수 있어요.
                </p>
                <SmallButton onClick={() => void redraft(meeting)}>
                  다시 만들기
                </SmallButton>
              </div>
            )}
            {form.topics.map((topic) => (
              <TopicEditor
                key={topic.id}
                topic={topic}
                savable={meeting.memorySavable}
                onChange={(next) => change(withTopic(form, next))}
                onUnfold={(next) =>
                  setView({ ...view, form: withTopic(form, next) })
                }
                onFocus={(at) => setFocusOn({ at })}
              />
            ))}
            <SmallButton className="self-start" onClick={addTopic}>
              안건 더하기
            </SmallButton>
            <SavedAlready
              meeting={meeting}
              form={form}
              onChange={(next, unpicked) => {
                // 고른 것을 풀어도 내가 쓰던 글은 남는다.
                setView({
                  ...view,
                  form: next,
                  kept: unpicked ? [...kept, unpicked] : kept,
                });
                setEdited(true);
              }}
            />
          </fieldset>
        )}
        {meeting && kept.length > 0 && (
          <Mine
            kept={kept}
            meeting={meeting}
            busy={busy}
            onPlace={editable ? (each) => place(meeting, each) : null}
          />
        )}
        {editable && (
          <div className="min-w-0 text-xs text-muted-foreground">
            {left > 0 && (
              <p className="font-medium text-foreground">
                맡을 전문가를 고르지 않은 안건이 {left}개 있어요.
              </p>
            )}
            <p>
              남기면 이 방의 답변에 쓰여요.
              {!meeting.memorySavable &&
                ' 이 방에서는 기억으로 남길 수 없어요.'}
            </p>
          </div>
        )}
        {failure && (
          <p
            role="alert"
            className="min-w-0 text-sm text-destructive [overflow-wrap:anywhere]"
          >
            {failure}
          </p>
        )}
        <AlertDialogFooter>
          <AlertDialogCancel disabled={busy}>
            {editable ? '취소' : '닫기'}
          </AlertDialogCancel>
          {editable && (
            <Button disabled={busy} onClick={() => void save(meeting)}>
              {busy
                ? '남기는 중…'
                : meeting.status === 'SAVED'
                  ? '고친 대로 남기기'
                  : '남기기'}
            </Button>
          )}
        </AlertDialogFooter>
      </AlertDialogContent>
    </AlertDialog>
  );
}

/** 남지 않았다고 서버가 분명히 답한 것. 그사이 바뀐 것(409)은 지금 기록을 봐야 안다. */
const isRefusal = (cause: unknown) =>
  cause instanceof MeetingError &&
  cause.status < 500 &&
  (cause.status !== 409 || cause.code === 'MEETING_ROOM_CLOSED');

const deletedNotice = ({ deletedBy }: Meeting) =>
  `${by(deletedBy)} 이 기록을 지웠어요. 다시 남기려면 창을 닫고 [이 회의 기억하기]를 눌러 주세요.`;

/** 기다리던 초안이 오거나, 기다리는 사이 남이 먼저 남긴 때의 말. */
function arrivedNotice(now: Meeting): string {
  switch (now.status) {
    case 'DRAFTED':
      return '초안이 나왔어요. 확인하고 남겨 주세요.';
    case 'SAVED':
      return firstNotice(now);
    case 'DELETED':
      return deletedNotice(now);
    default:
      return '';
  }
}

const PICK_AGAIN =
  '뺀 줄, 바꾼 전문가, 잇지 않기, 기억으로 남기기는 다시 골라 주세요.';
const firstNotice = ({ savedBy }: Meeting) =>
  `${by(savedBy)} 먼저 남겼어요. 아래는 남긴 기록이에요. ${PICK_AGAIN}`;

/** form은 겹치기 전의 폼이다. */
function conflictNotice(
  before: Meeting,
  now: Meeting,
  form: MeetingForm,
): string {
  const redrafted =
    before.status === 'FAILED' && now.version !== before.version;
  switch (now.status) {
    case 'SAVED':
      if (before.status !== 'SAVED')
        return `${firstNotice(now)}${
          Object.keys(form.replaced).length > 0
            ? ' 바꾸기로 고른 안건은 [회의 기록]에서 확인해 주세요.'
            : ''
        }`;
      return now.version === before.version
        ? `그사이 이 기록의 줄이 지워졌어요. 아래는 지금 기록이에요. ${PICK_AGAIN}`
        : `그사이 ${by(now.updatedBy)} 이 기록을 고쳤어요. 아래는 지금 기록이에요. ${PICK_AGAIN}`;
    case 'DRAFTING':
      return '다른 사람이 초안을 다시 만들고 있어요.';
    case 'DELETED':
      return deletedNotice(now);
    default:
      if (redrafted)
        return now.status === 'FAILED'
          ? '다른 사람이 초안을 다시 만들었지만 실패했어요. 직접 쓴 글은 그대로 두었어요.'
          : '다른 사람이 초안을 다시 만들었어요. 직접 쓴 글 아래에 초안의 줄을 더했어요. 확인하고 남겨 주세요.';
      return '그사이 이 방의 다른 회의 기록이 바뀌었어요. 고친 글은 그대로 두었어요. 이어짐과 바꾸기도 다시 확인해 주세요.';
  }
}

function MeetingNotes({
  meeting,
  form,
}: { meeting: Meeting; form: MeetingForm }) {
  const { status, skipped, range, grade, draft, lines } = meeting;
  const notes = [
    skipped > 0 &&
      `앞부분 메시지 ${skipped}개는 초안에 담지 못했어요. 날짜를 정해 회의록을 다시 부탁하거나 직접 더해 주세요.`,
    range.unread &&
      `회의록이 읽지 못한 부분이 있어요: ${withoutDisguising(range.unread)}`,
    grade === 'SECRET' && '기밀 회의라 물어볼 때만 내용을 읽어요.',
    grade === 'PENDING' &&
      '보안 등급이 아직 정해지지 않은 파일이 있어 기밀처럼 다뤄요. 물어볼 때만 내용을 읽어요.',
    form.topics.length === 0 &&
      status === 'DRAFTED' &&
      (draft.length === 0
        ? '정리할 안건을 찾지 못했어요. 직접 더할 수 있어요.'
        : '모두 이미 남긴 안건이에요. 바꿀 것을 고르거나 새 안건을 더해 주세요.'),
    status === 'SAVED' &&
      lines.length === 0 &&
      '이 회의 기록에는 따로 남은 줄이 없어요.',
  ].filter((note) => typeof note === 'string');
  if (notes.length === 0) return null;
  return (
    <ul className="flex min-w-0 flex-col gap-1 text-sm text-muted-foreground [overflow-wrap:anywhere]">
      {notes.map((note) => (
        <li key={note}>{note}</li>
      ))}
    </ul>
  );
}

function TopicEditor({
  topic,
  savable,
  onChange,
  onUnfold,
  onFocus,
}: {
  topic: FormTopic;
  savable: boolean;
  onChange: (topic: FormTopic) => void;
  onUnfold: (topic: FormTopic) => void;
  onFocus: (at: string) => void;
}) {
  return (
    <section className="flex min-w-0 flex-col gap-3 rounded-lg border p-3">
      <ShortField
        id={`${topic.id}:topic`}
        label="안건 이름"
        value={topic.topic}
        onChange={(name) => onChange({ ...topic, topic: name })}
      />
      <ExpertsField
        id={`${topic.id}:experts`}
        legend="맡은 전문가"
        value={topic.agents}
        onChange={(agents) => onChange({ ...topic, agents })}
      />
      <ul className="flex min-w-0 flex-col gap-4">
        {topic.lines.map((line) => (
          <LineEditor
            key={line.id}
            line={line}
            topicAgents={topic.agents}
            savable={savable}
            onChange={(next) => onChange(withLine(topic, next))}
            onOpen={(open) => onUnfold(withLine(topic, { ...line, open }))}
          />
        ))}
      </ul>
      <SmallButton
        className="self-start"
        aria-label={`줄 더하기: ${withoutDisguising(topic.topic) || '새 안건'}`}
        onClick={() => {
          const line = writtenLine();
          onChange({ ...topic, lines: [...topic.lines, line] });
          onFocus(`${line.id}:text`);
        }}
      >
        줄 더하기
      </SmallButton>
    </section>
  );
}

/** 이미 남긴 안건. 달라진 것만 [바꾸기]를 고를 수 있다. */
function SavedAlready({
  meeting,
  form,
  onChange,
}: {
  meeting: Meeting;
  form: MeetingForm;
  onChange: (form: MeetingForm, unpicked: KeptLine | null) => void;
}) {
  const lines = meeting.draft.filter(({ match }) => match === 'SAME');
  if (lines.length === 0) return null;
  const differs = ({ key, changed }: MeetingDraftLine) =>
    changed || Boolean(form.replaced[key]?.mine);
  const count = lines.filter(differs).length;
  return (
    <details open={count > 0} className="min-w-0 text-sm">
      <summary>
        이미 남긴 안건 {lines.length}개{count > 0 && ` · 달라진 것 ${count}개`}
      </summary>
      <ul className="mt-2 flex min-w-0 flex-col gap-3">
        {lines.map((line) => {
          const saved = line.saved as MeetingLineRef;
          const { [line.key]: picked, ...others } = form.replaced;
          return (
            <li
              key={line.key}
              id={`${line.key}:saved`}
              className="flex min-w-0 flex-col gap-2 rounded-lg border p-3 [overflow-wrap:anywhere]"
            >
              <p className="font-medium">{withoutDisguising(saved.topic)}</p>
              {differs(line) ? (
                <>
                  <div>
                    <p className="text-xs">남긴 글</p>
                    <LineText line={saved} />
                  </div>
                  <div>
                    <p className="text-xs">
                      {picked?.mine ? '내가 쓰던 글' : '새로 정리한 글'}
                    </p>
                    <LineText
                      line={replacementOf(line, picked?.mine ?? null)}
                    />
                  </div>
                  <p className="text-xs text-muted-foreground">
                    {expertsText(saved.agents)} (그대로 둬요)
                    {saved.memory && ` · ${memoryLabel(saved.memory)}`}
                  </p>
                  {form.unpicked.includes(line.key) && (
                    <p className="text-xs font-medium">
                      남긴 글이 그사이 바뀌었어요. 다시 골라 주세요.
                    </p>
                  )}
                  <label className="flex items-center gap-1.5">
                    <input
                      type="checkbox"
                      aria-label={`새로 정리한 글로 바꾸기: ${withoutDisguising(saved.text)}`}
                      checked={picked !== undefined}
                      onChange={(event) =>
                        onChange(
                          {
                            ...form,
                            replaced: event.target.checked
                              ? { ...others, [line.key]: { saved, mine: null } }
                              : others,
                            unpicked: form.unpicked.filter(
                              (key) => key !== line.key,
                            ),
                          },
                          picked?.mine ?? null,
                        )
                      }
                    />
                    새로 정리한 글로 바꾸기
                  </label>
                </>
              ) : (
                <LineText line={saved} />
              )}
            </li>
          );
        })}
      </ul>
    </details>
  );
}

/** 지금 기록에 얹지 못한 내 글. 사람이 하나씩 옮긴다. */
function Mine({
  kept,
  meeting,
  busy,
  onPlace,
}: {
  kept: KeptLine[];
  meeting: Meeting;
  busy: boolean;
  onPlace: ((kept: KeptLine) => void) | null;
}) {
  return (
    <section className="flex min-w-0 flex-col gap-2 rounded-lg border border-dashed p-3">
      <h3 className="text-sm font-medium">내가 쓰던 글</h3>
      <ul aria-label="내가 쓰던 글" className="flex min-w-0 flex-col gap-3">
        {kept.map((each, index) => {
          const label =
            placeOf(each, meeting) === null ? '줄로 더하기' : '이 글로 바꾸기';
          return (
            <li
              key={`${each.line.id}:${index}`}
              className="flex min-w-0 flex-col items-start gap-1"
            >
              <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
                {withoutDisguising(each.topic)}
              </p>
              <LineText line={each.line} />
              {onPlace && (
                <SmallButton
                  disabled={busy}
                  aria-label={`${label}: ${withoutDisguising(each.line.text)}`}
                  onClick={() => onPlace(each)}
                >
                  {label}
                </SmallButton>
              )}
            </li>
          );
        })}
      </ul>
    </section>
  );
}
