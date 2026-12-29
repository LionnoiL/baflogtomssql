package ua.haponov.controllers;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ua.haponov.bases.InfoBases;

import java.util.List;

@RestController
@RequestMapping("/api/bases")
@RequiredArgsConstructor
public class BasesController {

    private final InfoBases bases;

    public record BaseDto(String id, String name) {
    }

    @GetMapping
    public List<BaseDto> getBases() {
        return bases.all().stream().map(base -> new BaseDto(base.id(), base.name())).toList();
    }
}
