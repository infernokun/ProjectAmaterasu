package com.infernokun.amaterasu.controllers.entity.ctf;

import com.infernokun.amaterasu.controllers.BaseController;
import com.infernokun.amaterasu.models.ApiResponse;
import com.infernokun.amaterasu.models.entities.ctf.dto.TryItView;
import com.infernokun.amaterasu.services.entity.ctf.LabTestService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.ResponseEntity;

/** Try it: an author's test copy of a lab and the questions they answered in it. SecurityConfig limits it to authors. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/room/{roomId}/try")
public class RoomTryController extends BaseController {
    private final LabTestService labTestService;

    /** {@code answer}: a flag question's answer. {@code code}: a code question's code; a check question needs neither. */
    public record AnswerRequest(String questionId, String answer, String code) {
    }

    @GetMapping
    public ResponseEntity<ApiResponse<TryItView>> view(@PathVariable String roomId) {
        return createSuccessResponse(labTestService.view(roomId), "Try it");
    }

    @PostMapping("/start")
    public ResponseEntity<ApiResponse<TryItView.Action>> start(@PathVariable String roomId) {
        TryItView.Action result = labTestService.start(roomId);
        return createSuccessResponse(result, result.message());
    }

    @PostMapping("/stop")
    public ResponseEntity<ApiResponse<TryItView.Action>> stop(@PathVariable String roomId) {
        TryItView.Action result = labTestService.stop(roomId);
        return createSuccessResponse(result, result.message());
    }

    @PostMapping("/answer")
    public ResponseEntity<ApiResponse<TryItView.Answer>> answer(@PathVariable String roomId, @RequestBody AnswerRequest request) {
        if (request == null || request.questionId() == null || request.questionId().isBlank()) {
            throw new IllegalArgumentException("Pick a question to answer");
        }
        TryItView.Answer result = labTestService.answer(roomId, request.questionId(), request.answer(), request.code());
        return createSuccessResponse(result, result.message());
    }
}
