--liquibase formatted sql

--changeset gdamiens:availability
--comment: Availability of what the service depends on, per hour (UTC): the monitored sites checked every minute, each PRIM API at each call
CREATE TABLE public.availability_hourly (
    hour          timestamptz  NOT NULL,
    target        varchar(200) NOT NULL,
    checks        integer      NOT NULL,
    failures      integer      NOT NULL,
    total_millis  bigint       NOT NULL,
    max_millis    integer      NOT NULL,
    PRIMARY KEY (hour, target)
);
--rollback DROP TABLE public.availability_hourly;
