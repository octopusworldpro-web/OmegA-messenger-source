module github.com/octopusworldpro-web/omega-messenger-e2ee

go 1.27.0

toolchain go1.27.5

require (
	github.com/google/uuid v1.6.0
	github.com/rs/zerolog v1.35.1
	go.mau.fi/mautrix-meta v0.0.0-20261223023547-fcd011b4fe66
	go.mau.fi/util v0.12.0
	go.mau.fi/whatsmeow v0.0.0-20261216125811-64f1e9c15737
	golang.org/x/sys v0.51.0
	google.golang.org/protobuf v1.36.12
	golang.org/x/mobile v0.0.0-20261210021432-8278c22f72ca
)

tool golang.org/x/mobile/cmd/gobind

replace github.com/imroc/req/v3 => github.com/beeper/req/v3 v3.0.0-20261112020631-42bebc180e13
