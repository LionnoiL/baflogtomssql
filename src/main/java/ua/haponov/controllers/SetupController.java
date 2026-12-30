package ua.haponov.controllers;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.context.MessageSource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import ua.haponov.setup.BaseForm;
import ua.haponov.setup.MssqlServer;
import ua.haponov.setup.SetupException;
import ua.haponov.setup.SetupPage;
import ua.haponov.setup.SetupService;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/** Страница настройки: подключение к MS SQL и список баз. Как и все, что не открыто читателю явно, - только администратору. */
@Controller
@RequestMapping("/setup")
@RequiredArgsConstructor
public class SetupController {

    private static final String REDIRECT = "redirect:/setup";
    private static final List<String> PROXY_HEADERS = List.of("Forwarded", "X-Forwarded-For", "X-Forwarded-Proto",
            "X-Forwarded-Host", "X-Real-IP", "Via");

    /** Значения формы подключения для повторного показа. Пароля здесь нет. */
    public record ConnectionForm(String mode, String server, String port, String login, String newLogin) {
        static final ConnectionForm EMPTY = new ConnectionForm("admin", "localhost", "", "", "baflog");
    }

    private final SetupService setup;
    private final SetupPage page;
    private final MessageSource messages;

    @GetMapping
    public String show(@RequestParam(required = false) String name, @RequestParam(required = false) String journal,
                       Model model, HttpServletRequest request) {
        return view(model, request, page.newForm(name, journal), ConnectionForm.EMPTY);
    }

    @PostMapping("/connection")
    public String connect(@RequestParam String mode, @RequestParam String server, @RequestParam(defaultValue = "") String port,
                          @RequestParam(defaultValue = "") String login, @RequestParam(defaultValue = "") String password,
                          @RequestParam(defaultValue = "") String newLogin,
                          Model model, HttpServletRequest request, HttpServletResponse response, Locale locale) {
        ConnectionForm form = new ConnectionForm(mode, server.trim(), port.trim(), login.trim(), newLogin.trim());
        return run(() -> {
            if (mode.equals("windows")) {
                setup.connectWithWindowsAccount(form.server(), form.port());
                return REDIRECT;
            }
            if (!isPasswordSafe(request)) {
                throw new SetupException("password-over-http");
            }
            if (mode.equals("ready")) {
                setup.connectWithReadyLogin(form.server(), form.port(), form.login(), password);
            } else {
                setup.connectAsAdministrator(form.server(), form.port(), form.login(), password, form.newLogin());
            }
            return REDIRECT;
        }, model, request, response, locale, page.newForm(null, null), form);
    }

    @PostMapping("/connection/forget")
    public String forget(Model model, HttpServletRequest request, HttpServletResponse response, Locale locale) {
        return action(setup::forgetConnection, model, request, response, locale);
    }

    @PostMapping("/bases")
    public String add(BaseForm form, @RequestParam(defaultValue = "") String confirmed,
                      Model model, HttpServletRequest request, HttpServletResponse response, Locale locale) {
        return run(() -> {
            MssqlServer.Database existing = setup.add(form, confirmed);
            if (existing == null) {
                return REDIRECT;
            }
            model.addAttribute("existing", existing);
            return view(model, request, page.complete(form), ConnectionForm.EMPTY);
        }, model, request, response, locale, form, ConnectionForm.EMPTY);
    }

    @PostMapping("/pending/continue")
    public String continuePending(Model model, HttpServletRequest request, HttpServletResponse response, Locale locale) {
        return action(setup::continuePending, model, request, response, locale);
    }

    @PostMapping("/pending/cancel")
    public String cancelPending(Model model, HttpServletRequest request, HttpServletResponse response, Locale locale) {
        return action(setup::cancelPending, model, request, response, locale);
    }

    @PostMapping("/bases/detach")
    public String detach(@RequestParam String id, Model model, HttpServletRequest request, HttpServletResponse response, Locale locale) {
        return action(() -> setup.detach(id), model, request, response, locale);
    }

    @PostMapping("/bases/reattach")
    public String reattach(@RequestParam String id, Model model, HttpServletRequest request, HttpServletResponse response, Locale locale) {
        return action(() -> setup.reattach(id), model, request, response, locale);
    }

    private String action(Runnable action, Model model, HttpServletRequest request, HttpServletResponse response, Locale locale) {
        return run(() -> {
            action.run();
            return REDIRECT;
        }, model, request, response, locale, page.newForm(null, null), ConnectionForm.EMPTY);
    }

    private String run(Supplier<String> action, Model model, HttpServletRequest request, HttpServletResponse response,
                       Locale locale, BaseForm form, ConnectionForm connectionForm) {
        try {
            return action.get();
        } catch (SetupException e) {
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            model.addAttribute("error", messages.getMessage("setup.error." + e.getKey(), e.getArgs(), locale));
            return view(model, request, form, connectionForm);
        }
    }

    private String view(Model model, HttpServletRequest request, BaseForm form, ConnectionForm connectionForm) {
        page.fill(model);
        model.addAttribute("form", form);
        model.addAttribute("connectionForm", connectionForm);
        model.addAttribute("passwordSafe", isPasswordSafe(request));
        return "setup";
    }

    /**
     * Пароль MS SQL принимается по HTTPS или с самого сервера. Заголовкам прокси верить нельзя, поэтому они только
     * отменяют доверие: через прокси на этом же сервере запрос мог прийти по сети открытым текстом.
     */
    static boolean isPasswordSafe(HttpServletRequest request) {
        if (request.isSecure()) {
            return true;
        }
        if (PROXY_HEADERS.stream().anyMatch(name -> request.getHeader(name) != null)) {
            return false;
        }
        String client = request.getRemoteAddr();
        try {
            return client != null && !client.isEmpty()
                    && (InetAddress.getByName(client).isLoopbackAddress() || client.equals(request.getLocalAddr()));
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
