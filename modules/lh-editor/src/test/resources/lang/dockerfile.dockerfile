# comment
FROM alpine:3 AS base
ENV A=1 B="two"
RUN apk add --no-cache curl \
  && echo ${A}
