# How to use the Algolia plugin

Index, search, and delete records in Algolia from Kestra flows.

## Authentication

Set `applicationId` to your Algolia application ID and `apiKey` to your Algolia Admin API Key (both required). Store secrets in [secrets](https://kestra.io/docs/concepts/secret) and set connection properties on each task. To reach Algolia through a proxy, set the optional `proxy` property (`type: HTTP`, `address`, `port`, and optionally `username`/`password`).

## Tasks

`Index` adds or updates records in an `indexName` — set `objects` as a list of maps (each map is one record).

`Search` queries an `indexName` — optionally pass Algolia search `params` as a map (e.g. `filters`, `hitsPerPage`, `facets`). The output includes `hits` and `nbHits`.

`Delete` removes records from an `indexName` by `objectIds` (a list of record ID strings).
