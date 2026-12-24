package com.tomatolive.eval.controller;

import com.tomatolive.eval.dto.EvalActorsRequest;
import com.tomatolive.eval.dto.EvalActorsResponse;
import com.tomatolive.eval.service.EvalActorsService;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
@ConditionalOnProperty(name = "tomato.eval.actors-enabled", havingValue = "true")
public class EvalActorsController {

    private final EvalActorsService evalActorsService;

    public EvalActorsController(EvalActorsService evalActorsService) {
        this.evalActorsService = evalActorsService;
    }

    @PostMapping("/actors")
    @ResponseStatus(HttpStatus.CREATED)
    public EvalActorsResponse bootstrapActors(@Valid @RequestBody EvalActorsRequest request) {
        return evalActorsService.bootstrapActors(request);
    }
}
