package webhook

import (
	"errors"
	"strings"
	"testing"
)

func mustValidator(t *testing.T, secret string) *Validator {
	t.Helper()
	v, err := NewValidator(secret)
	if err != nil {
		t.Fatalf("NewValidator(%q) returned error: %v", secret, err)
	}
	return v
}

// The vector published in GitHub's "Validating webhook deliveries" docs. If
// our HMAC construction ever drifts from GitHub's, this fails first.
func TestValidateAcceptsGitHubReferenceVector(t *testing.T) {
	const (
		secret    = "It's a Secret to Everybody"
		payload   = "Hello, World!"
		signature = "sha256=757107ea0eb2509fc211221cce984b8a37570b6d7586c22c46f4379c8b043e17"
	)

	v := mustValidator(t, secret)

	if err := v.Validate(signature, []byte(payload)); err != nil {
		t.Fatalf("Validate() rejected the reference vector: %v", err)
	}
	if got := v.Sign([]byte(payload)); got != signature {
		t.Fatalf("Sign() = %q, want %q", got, signature)
	}
}

func TestValidateRoundTrip(t *testing.T) {
	v := mustValidator(t, "top-secret")
	body := []byte(`{"action":"opened","number":7}`)

	if err := v.Validate(v.Sign(body), body); err != nil {
		t.Fatalf("Validate() rejected a signature it produced: %v", err)
	}
}

func TestValidateRejects(t *testing.T) {
	v := mustValidator(t, "top-secret")
	body := []byte(`{"action":"opened"}`)
	valid := v.Sign(body)

	tests := []struct {
		name      string
		signature string
		body      []byte
		want      error
	}{
		{"empty header", "", body, ErrMissingSignature},
		{"missing prefix", strings.TrimPrefix(valid, "sha256="), body, ErrMalformedSignature},
		{"wrong prefix", "sha1=" + strings.TrimPrefix(valid, "sha256="), body, ErrMalformedSignature},
		{"not hex", "sha256=zzzz", body, ErrMalformedSignature},
		{"truncated digest", "sha256=abcd", body, ErrMalformedSignature},
		{"tampered body", valid, []byte(`{"action":"closed"}`), ErrSignatureMismatch},
		{"empty body", valid, nil, ErrSignatureMismatch},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			err := v.Validate(tc.signature, tc.body)
			if !errors.Is(err, tc.want) {
				t.Fatalf("Validate() error = %v, want %v", err, tc.want)
			}
		})
	}
}

func TestValidateRejectsForeignSecret(t *testing.T) {
	body := []byte(`{"action":"opened"}`)
	attacker := mustValidator(t, "guessed-secret")
	real := mustValidator(t, "real-secret")

	if err := real.Validate(attacker.Sign(body), body); !errors.Is(err, ErrSignatureMismatch) {
		t.Fatalf("Validate() error = %v, want %v", err, ErrSignatureMismatch)
	}
}

func TestNewValidatorRejectsEmptySecret(t *testing.T) {
	if _, err := NewValidator(""); err == nil {
		t.Fatal("NewValidator(\"\") returned no error; a blank secret would accept forged deliveries")
	}
}
