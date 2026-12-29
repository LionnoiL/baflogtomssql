package ua.haponov.services;

import java.time.LocalDateTime;

/** Запись журнала любого формата, готовая к загрузке. Коды - из справочников журнала, 0 - значения нет. */
record EventRow(long rowId, LocalDateTime date, int userCode, int eventCode, int computerCode, int appCode,
                int metadataCode, int severity, String comment, String dataInfo, String data,
                LocalDateTime transactionDate, int transactionId, int session) {
}
