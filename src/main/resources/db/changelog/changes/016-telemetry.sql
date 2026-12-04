--liquibase formatted sql

--changeset gdamiens:telemetry
--comment: Technical counts the apps send per Paris day (features used, errors and where, timings in buckets): sums over every device, nothing per device
CREATE TABLE public.telemetry_daily (
    day     date          NOT NULL,
    metric  varchar(200)  NOT NULL,
    count   bigint        NOT NULL,
    PRIMARY KEY (day, metric)
);
--rollback DROP TABLE public.telemetry_daily;
