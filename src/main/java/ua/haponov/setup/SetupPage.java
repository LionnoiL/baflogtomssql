package ua.haponov.setup;

import lombok.RequiredArgsConstructor;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.ui.Model;
import ua.haponov.bases.InfoBase;
import ua.haponov.bases.InfoBases;
import ua.haponov.bases.SetupStore;
import ua.haponov.bases.WindowsLogin;
import ua.haponov.services.DictionaryService;
import ua.haponov.services.SettingsService;
import ua.haponov.status.StatusService;

import java.util.List;
import java.util.stream.Collectors;

/** Данные для страницы /setup. Пароля сервисного логина среди них нет. */
@Component
@RequiredArgsConstructor
public class SetupPage {

    /** @param journalError ключ ошибки или null */
    public record FoundBase(String name, String journal, JournalInfo info, String journalError, boolean added) {
    }

    public record ConnectionView(String server, Integer port, String login, boolean oldTls) {
    }

    private final SetupStore store;
    private final InfoBases bases;
    private final StatusService status;
    private final ClusterBases cluster;
    private final SetupService setup;

    public BaseForm newForm(String name, String journal) {
        BaseForm form = new BaseForm(name, "", "", journal, "", "", List.of(SetupService.TRANSACTIONS));
        return form.name().isEmpty() ? form : setup.suggest(form);
    }

    /** Форма с подставленными именами: подтверждают именно то, что показано. */
    public BaseForm complete(BaseForm form) {
        return setup.suggest(form);
    }

    public void fill(Model model) {
        SetupStore.State state = store.state();
        boolean connected = state.isConnected() && !bases.isFromSettings();
        model.addAttribute("fromSettings", bases.isFromSettings());
        model.addAttribute("damaged", store.isDamaged());
        model.addAttribute("configDir", store.dir().toString());
        model.addAttribute("connection", connected ? new ConnectionView(state.connection().server(), state.connection().port(),
                state.connection().account(), state.connection().oldTls()) : null);
        model.addAttribute("windowsAccount", WindowsLogin.isAvailable() ? WindowsLogin.account() : null);
        model.addAttribute("status", status.report(bases.all(), LocaleContextHolder.getLocale()));
        model.addAttribute("journals", bases.all().stream().collect(Collectors.toMap(InfoBase::id, InfoBase::sqlitePath)));
        model.addAttribute("detached", state.detached());
        model.addAttribute("pending", state.pending() == null ? null : state.pending().base());
        model.addAttribute("events", DictionaryService.standardEvents().stream()
                .filter(event -> !SettingsService.TRANSACTION_EVENTS.contains(event.getCode())).toList());
        if (connected && state.pending() == null) {
            ClusterBases.Result found = cluster.find();
            model.addAttribute("found", found.bases().stream().map(this::describe).toList());
            model.addAttribute("foundError", found.error());
        }
    }

    private FoundBase describe(ClusterBases.ClusterBase base) {
        boolean added = setup.isAdded(base.journal());
        try {
            return new FoundBase(base.name(), base.journal(), JournalInfo.read(base.journal()), null, added);
        } catch (SetupException e) {
            return new FoundBase(base.name(), base.journal(), null, e.getKey(), added);
        }
    }
}
