package ua.haponov.bases;

import java.time.LocalDate;

/**
 * База 1С: ее журнал и база MS SQL, в которую он переносится.
 *
 * @param sqlitePath файл .lgd, папка 1Cv8Log или файл 1Cv8.lgf; название осталось от первого поддержанного формата
 * @param startDate  с какой даты начать первую загрузку текстового журнала; null - с начала
 */
public record InfoBase(String id, String name, String sqlitePath, String mssqlUrl, LocalDate startDate) {

    public InfoBase(String id, String name, String sqlitePath, String mssqlUrl) {
        this(id, name, sqlitePath, mssqlUrl, null);
    }
}
