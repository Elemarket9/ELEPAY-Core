# ELEPAY wallet sandbox

Use Java 25, Maven and a dedicated local PostgreSQL 18 database named `elepay_sandbox` owned by the `elepay` database role. Set `ELEPAY_DB_PASSWORD` to the role password. Override the connection with `ELEPAY_DB_URL` and `ELEPAY_DB_USER` if needed.

Run `mvn spring-boot:test-run -Dspring-boot.run.profiles=sandbox,dev -Dspring-boot.run.main-class=com.elepay.ElepayApplication`. The simulated networks are on the test classpath only; the packaged application refuses the `sandbox`, `dev` and `test` profiles. The server binds to loopback. The sandbox API uses simulated funds and assumes a trusted local caller.

Run `python3 scripts/smoke.py` with the service running. It uses fresh account names each time. Operation IDs identify requests. Reusing an ID with an identical body returns the original operation reference. A different body returns HTTP 409. Refunds reference the checkout UUID and the zero-based allocation line. The refund requires sufficient recipient balance.
