package ua.haponov.controllers;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ua.haponov.services.JournalChangeService;

@RestController
@RequestMapping("/api/journal")
@RequiredArgsConstructor
public class JournalController {

    private final JournalChangeService journalChangeService;

    /** Тело запроса - новый путь к журналу, показанный в предупреждении. */
    @PostMapping("/confirm")
    public ResponseEntity<Void> confirm(@RequestBody String path) {
        return ResponseEntity.status(journalChangeService.confirm(path) ? HttpStatus.OK : HttpStatus.CONFLICT).build();
    }
}
