/********************************************************
 파일명 : unsent-messages.tsx (components/collab)
 설 명 : 서버가 잃었거나(이슈 #557) 받아들이지 않았거나(이슈 #561) 보낸 직후 끊겨 닿지 못해(이슈 #564) 방에 보이지 못한 내
 메시지를 입력창 위에 보인다. 받아들이지 않은 이유는 방 위 배너가 알린다. 입력창은 보내는 순간 비워지므로, 여기서 내용을 보고
 그대로 다시 보내거나 지운다. 문구와 버튼 이름은 1:1의 전송 실패 표시(message.tsx)와 같다.
 *********************************************************/

import { toast } from 'sonner';

import { Button } from '@/components/ui/button';
import type { UnsentMessage } from '@/lib/chat/use-room';

export function UnsentMessages({
  messages,
  canSend,
  onResend,
  onDiscard,
}: {
  messages: UnsentMessage[];
  /** 연결이 열려 있는지. 닫혀 있으면 재전송을 막는다. */
  canSend: boolean;
  /** 다시 보낸다. 끊겨 있어 못 보냈으면 false. */
  onResend: (clientMsgId: string) => boolean;
  onDiscard: (clientMsgId: string) => void;
}) {
  if (messages.length === 0) return null;
  // 줄이 빠지면 다른 줄이 그 자리로 온다 — 두 번 누른 것의 두 번째가 그 줄까지 보내거나 지우지 않게 한다.
  const once = (run: () => void) => (event: React.MouseEvent) => {
    if (event.detail <= 1) run();
  };
  return (
    <ul className="mb-3 flex max-h-48 flex-col gap-2 overflow-y-auto">
      {messages.map((message) => (
        <li
          key={message.clientMsgId}
          className="flex items-center gap-2 rounded-lg border border-destructive/50 px-3 py-2 text-sm"
        >
          <div
            id={`unsent-${message.clientMsgId}`}
            role="alert"
            className="min-w-0 flex-1"
          >
            <p
              className={
                message.sending
                  ? 'text-xs text-muted-foreground'
                  : 'text-xs text-destructive'
              }
            >
              {message.sending
                ? '다시 보내는 중입니다.'
                : '메시지가 전송되지 않았습니다.'}
            </p>
            {message.content.trim() !== '' && (
              <p className="line-clamp-2 whitespace-pre-wrap break-words">
                {message.content}
              </p>
            )}
            {message.attachmentIds.length > 0 && (
              <p className="text-xs text-muted-foreground">
                첨부 {message.attachmentIds.length}개
              </p>
            )}
          </div>
          <Button
            type="button"
            variant="outline"
            className="h-fit shrink-0 px-2 py-1"
            aria-describedby={`unsent-${message.clientMsgId}`}
            disabled={!canSend || message.sending}
            onClick={once(() => {
              if (!onResend(message.clientMsgId)) {
                toast.error(
                  '연결이 끊겨 보내지 못했습니다. 다시 연결되면 보내주세요.',
                );
              }
            })}
          >
            재전송
          </Button>
          <Button
            type="button"
            variant="ghost"
            className="h-fit shrink-0 px-2 py-1"
            aria-describedby={`unsent-${message.clientMsgId}`}
            onClick={once(() => onDiscard(message.clientMsgId))}
          >
            삭제
          </Button>
        </li>
      ))}
    </ul>
  );
}
