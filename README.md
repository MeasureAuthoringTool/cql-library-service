# MADiE CQL Library Service

This is a Spring Boot micro-service which is responsible for operations associated with the MADiE Measure Micro Frontend.

`GET /cql-libraries/{id}` returns `version` as a string. Imported libraries preserve their
original version (for example, `2.0.0-ballot`); MADiE-authored libraries retain their
zero-padded revision format (for example, `2.0.000`).
Imported library details also include `namespaceCanonical` when the source package has a
canonical URL. MADiE-authored library details omit this field.

## Draft model compatibility

`POST /cql-libraries/draft/{id}` validates the requested model against the versioned library's model:

| Source model | Allowed draft models |
| --- | --- |
| QI-Core v4.1.1 | QI-Core v6.0.0, US Quality Core v0.5.0 |
| QI-Core v6.0.0 | QI-Core v6.0.0, US Quality Core v0.5.0 |
| US Quality Core v0.5.0 | US Quality Core v0.5.0 |

This table applies only to transitions between these three models. Transitions involving other models retain their existing behavior. Invalid transitions return HTTP 400 with a draft error identifying the source and target models. Existing authorization, single-draft, and newer-version restrictions still apply.

## Running Locally

The application can be run as a spring-boot application. It requires a locally running MongoDb instance.

The MongoDb instance can be run with 

```
docker compose down --remove-orphans && docker volume prune && docker compose build --no-cache && docker compose up --force-recreate --build madie-cql-library-mongo
```

The application can also be run in a Docker container.  This can be done by running

```
docker compose down --remove-orphans && docker volume prune && docker compose build --no-cache && docker compose up --force-recreate --build madie-cql-library
```

When the application runs with a spring.profile=IT it will use the madie-cql-library-mongo service running in the container.  Running the application with no profile will allow the configuration that contains environment variables to be passed in.  This is how the ENTRY is configured in the dev-madie.hcqis.org instance that allows the application to run

## Testing
The application can be check for "health" by running Spring actuator endpoints.  For example, 

```
curl --location --request GET 'http://localhost:8080/api/actuator/health'
```

## Coverage