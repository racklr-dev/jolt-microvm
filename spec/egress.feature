@covered-by jolt.tapmasq.config
Feature: Egress domain-gating config
  The dnsmasq config the live /allow (egress-allow!) rewrites: an allow-listed
  domain gets a server=/domain/upstream line (so it resolves), and everything
  else is sinkholed by address=/#/0.0.0.0.

    @covered-by jolt.tapmasq.config/dnsmasq-config
    @covered-by-writ jolt.egress-config-spec
    @covered-by-test jolt.egress-config-test/allow-list-forwards-and-sinkholes
  Scenario: an allow-listed domain is forwarded and the rest sinkholed
    Given a fresh context
    Then the dnsmasq config for example.com forwards it and sinkholes the rest
