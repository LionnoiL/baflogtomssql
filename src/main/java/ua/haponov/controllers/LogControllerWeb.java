package ua.haponov.controllers;

import lombok.RequiredArgsConstructor;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import ua.haponov.bases.BaseContext;
import ua.haponov.bases.InfoBases;
import ua.haponov.bases.JournalPath;
import ua.haponov.dto.*;
import ua.haponov.services.DictionaryService;
import ua.haponov.services.JournalChangeService;
import ua.haponov.services.LogService;
import ua.haponov.services.SettingsService;
import ua.haponov.status.StatusService;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

@Controller
@RequestMapping("/logs")
@RequiredArgsConstructor
public class LogControllerWeb {

    private final LogService logService;
    private final DictionaryService dictionaryService;
    private final InfoBases infoBases;
    private final StatusService statusService;
    private final JournalChangeService journalChangeService;

    @GetMapping
    public String showLogsPage(
            @RequestParam(required = false, defaultValue = "0") int page,
            @RequestParam(required = false, defaultValue = "50") int size,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,
            @RequestParam(required = false) List<Integer> levels,
            @RequestParam(required = false) List<Integer> sources,
            @RequestParam(required = false) List<Integer> users,
            @RequestParam(required = false) List<Integer> computers,
            @RequestParam(required = false) List<Integer> events,
            @RequestParam(required = false) List<Integer> metadata,
            Model model) {

        if (from == null) {
            from = LocalDate.now().atStartOfDay();
        }
        if (to == null) {
            to = LocalDate.now().atTime(23, 59, 59);
        }

        List<SeverityLevel> severityLevels = dictionaryService.getSeverityLevels();
        List<Application> appSources = dictionaryService.getApplications();
        List<Computer> computerSources = dictionaryService.getComputers();
        List<Event> eventSources = dictionaryService.getEventNames();
        List<Metadata> metadataSources = dictionaryService.getMetadata();
        List<User> userSources = dictionaryService.getUsers();

        eventSources.sort(Comparator.comparing(Event::getName));

        String guidSearch = isGuid(search) ? search : null;
        String textSearch = !isGuid(search) ? search : null;

        Map<String, Object> logsData = logService.getLogsPaged(
                page, size, guidSearch, textSearch, from, endOfSecond(to), computers,
                users, sources, events, levels, metadata);

        model.addAttribute("bases", infoBases.all());
        model.addAttribute("currentBase", BaseContext.current());
        model.addAttribute("textJournal", JournalPath.isTextJournal(BaseContext.current().sqlitePath()));
        model.addAttribute("transactionEvents", String.join(" ", SettingsService.TRANSACTION_EVENTS));
        model.addAttribute("status", statusService.report(List.of(BaseContext.current()), LocaleContextHolder.getLocale()));
        model.addAttribute("journalChange", journalChangeService.current());
        model.addAttribute("severityLevels", severityLevels);
        model.addAttribute("appSources", appSources);
        model.addAttribute("computerSources", computerSources);
        model.addAttribute("eventSources", eventSources);
        model.addAttribute("metadataSources", metadataSources);
        model.addAttribute("userSources", userSources);
        model.addAttribute("logs", logsData.get("content"));
        model.addAttribute("search", search);
        model.addAttribute("from", from);
        model.addAttribute("to", to);
        model.addAttribute("levels", levels);
        model.addAttribute("sources", sources);
        model.addAttribute("users", users);
        model.addAttribute("computers", computers);
        model.addAttribute("events", events);
        model.addAttribute("metadata", metadata);

        model.addAttribute("currentPage", logsData.get("page"));
        model.addAttribute("pageSize", logsData.get("size"));
        model.addAttribute("totalPages", logsData.get("totalPages"));

        return "logs";
    }

    /** Поле ввода передает время без долей секунды, а у событий они есть: конец периода включает всю секунду. */
    private static LocalDateTime endOfSecond(LocalDateTime time) {
        return time.getNano() == 0 ? time.plusNanos(999_000_000) : time;
    }

    private boolean isGuid(String search) {
        if (search == null || search.isBlank()) {
            return false;
        }
        try {
            java.util.UUID.fromString(search);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
