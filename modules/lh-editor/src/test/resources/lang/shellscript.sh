#!/bin/sh
curl -X POST 'https://x.example/a?b=1' \
  -H "Content-Type: application/json" \
  --data-raw '{
  "a": "it is"
}' # done
if [ -n "$TOKEN" ]; then echo ${TOKEN}; fi
