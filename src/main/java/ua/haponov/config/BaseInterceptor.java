package ua.haponov.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;
import ua.haponov.bases.BaseContext;
import ua.haponov.bases.InfoBase;
import ua.haponov.bases.InfoBases;
import ua.haponov.bases.SchemaInitializer;

import java.io.IOException;
import java.util.List;

/**
 * Выбирает базу по параметру base. Без параметра читается первая база из списка, но менять данные
 * при нескольких базах можно только с явным указанием: иначе настройка попала бы не в ту базу.
 */
@Component
@RequiredArgsConstructor
public class BaseInterceptor implements HandlerInterceptor {

    private final InfoBases bases;
    private final SchemaInitializer schema;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        List<InfoBase> all = bases.all();
        if (all.isEmpty()) {
            if (request.getRequestURI().equals(request.getContextPath() + "/logs")) {
                response.sendRedirect(request.getContextPath() + "/setup");
                return false;
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "No bases are configured yet, add one on the /setup page");
        }
        String id = request.getParameter("base");
        InfoBase base;
        if (id != null && !id.isEmpty()) {
            base = bases.find(id).orElseThrow(() ->
                    new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown base"));
        } else if (all.size() == 1 || HttpMethod.GET.matches(request.getMethod())) {
            base = all.get(0);
        } else {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Parameter 'base' is required");
        }

        BaseContext.set(base);
        try {
            schema.ensureReady();
        } catch (RuntimeException e) {
            BaseContext.clear(); // afterCompletion для этого перехватчика уже не вызовется
            throw e;
        }
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        BaseContext.clear();
    }
}
