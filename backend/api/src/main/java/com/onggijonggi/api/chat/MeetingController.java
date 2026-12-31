package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.auth.CurrentActorProvider;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Class Name : MeetingController.java
 * Description : 회의 기록의 API(#619). 회의록 답변에서 초안을 만들고, 사람이 확인해 남기고, 고치고, 지우고, 정한 줄을 기억으로 보낸다.
 */
@RestController
@RequestMapping("/api/threads/{threadId}/meetings")
public class MeetingController {

	private final CurrentActorProvider actors;
	private final MeetingService meetings;
	private final MeetingDrafter drafter;
	private final RankedDisplayNames names;

	public MeetingController(CurrentActorProvider actors, MeetingService meetings, MeetingDrafter drafter, RankedDisplayNames names) {
		this.actors = actors;
		this.meetings = meetings;
		this.drafter = drafter;
		this.names = names;
	}

	public record StartRequest(@NotNull UUID answerId) {
	}

	public record Meetings(List<MeetingView> meetings) {
	}

	/** @param line 보낸 줄. null이면 저장하지 않았고, similar에서 어떻게 할지 골라 다시 보낸다 */
	public record SentLine(MeetingView.Line line, List<MeetingView.Similar> similar, boolean similarityChecked) {
	}

	/** 이미 있으면 있는 것을 돌려준다. */
	@PostMapping
	public Mono<MeetingView> start(@PathVariable UUID threadId, @Valid @RequestBody StartRequest request) {
		return drafting(actor -> meetings.start(threadId, request.answerId(), actor));
	}

	@GetMapping
	public Mono<Meetings> list(@PathVariable UUID threadId) {
		return named(actor -> meetings.list(threadId, actor)).map(Meetings::new);
	}

	@GetMapping("/{id}")
	public Mono<MeetingView> get(@PathVariable UUID threadId, @PathVariable UUID id) {
		return drafting(actor -> meetings.get(threadId, id, actor));
	}

	/** 만들지 못한 초안을 처음부터 다시 만든다. */
	@PostMapping("/{id}/draft")
	public Mono<MeetingView> retry(@PathVariable UUID threadId, @PathVariable UUID id) {
		return drafting(actor -> meetings.retry(threadId, id, actor));
	}

	/** 초안을 남기거나 남긴 기록을 고친다. */
	@PutMapping("/{id}")
	public Mono<MeetingView> save(@PathVariable UUID threadId, @PathVariable UUID id, @RequestBody MeetingService.SaveRequest request) {
		return one(actor -> meetings.save(threadId, id, actor, request));
	}

	/** 정한 줄 하나를 기억으로 보낸다. 같은 요청을 다시 보내면 앞 결과를 돌려준다. */
	@PostMapping("/{id}/lines/{lineId}/memory")
	public Mono<SentLine> send(@PathVariable UUID threadId, @PathVariable UUID id, @PathVariable UUID lineId,
			@Valid @RequestBody MeetingService.SendRequest request) {
		return actors.currentActor().flatMap(actor -> Mono.fromCallable(() -> meetings.send(threadId, id, lineId, actor, request))
				.subscribeOn(Schedulers.boundedElastic()))
				.flatMap(sent -> named(sent.meeting() == null ? List.of() : List.of(sent.meeting())).map(views -> new SentLine(views.stream()
						.flatMap(view -> view.lines().stream()).filter(line -> line.id().equals(sent.line())).findFirst().orElse(null), sent.similar(),
						sent.similarityChecked())));
	}

	@DeleteMapping("/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> delete(@PathVariable UUID threadId, @PathVariable UUID id, @RequestParam int version) {
		return actors.currentActor().flatMap(actor -> Mono.<Void>fromRunnable(() -> meetings.delete(threadId, id, actor, version))
				.subscribeOn(Schedulers.boundedElastic()));
	}

	/** 만드는 중인 초안이면 만들게 한다. 이미 만들고 있으면 아무 일도 하지 않는다. 화면이 그사이 닫혀도 만들도록, 읽은 자리에서 바로 건다. */
	private Mono<MeetingView> drafting(Function<CurrentActor, MeetingView> call) {
		return one(actor -> {
			MeetingView view = call.apply(actor);
			if (MeetingService.DRAFTING.equals(view.status())) drafter.resume(view.id());
			return view;
		});
	}

	private Mono<MeetingView> one(Function<CurrentActor, MeetingView> call) {
		return named(actor -> List.of(call.apply(actor))).map(views -> views.get(0));
	}

	private Mono<List<MeetingView>> named(Function<CurrentActor, List<MeetingView>> call) {
		return actors.currentActor().flatMap(actor -> Mono.fromCallable(() -> call.apply(actor)).subscribeOn(Schedulers.boundedElastic()))
				.flatMap(this::named);
	}

	private Mono<List<MeetingView>> named(List<MeetingView> views) {
		return Flux.fromStream(views.stream().flatMap(MeetingView::people).distinct())
				.flatMap(subject -> names.displayName(subject).map(name -> Map.entry(subject, name)), 8)
				.collect(HashMap<String, String>::new, (found, name) -> name.getValue().ifPresent(value -> found.put(name.getKey(), value)))
				.map(found -> views.stream().map(view -> view.named(found)).toList());
	}
}
