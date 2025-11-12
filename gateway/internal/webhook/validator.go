// Package webhook validates inbound GitHub webhook deliveries.
package webhook

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"strings"
)

// GitHub delivery headers.
const (
	SignatureHeader = "X-Hub-Signature-256"
	EventHeader     = "X-GitHub-Event"
	DeliveryHeader  = "X-GitHub-Delivery"

	signaturePrefix = "sha256="
)

// Validation failures. They are deliberately coarse so that handlers cannot
// leak which part of a forged signature was wrong.
var (
	ErrMissingSignature   = errors.New("webhook: missing X-Hub-Signature-256 header")
	ErrMalformedSignature = errors.New("webhook: malformed signature header")
	ErrSignatureMismatch  = errors.New("webhook: signature does not match payload")
)

// Validator verifies the HMAC-SHA256 signature GitHub attaches to every
// webhook delivery.
type Validator struct {
	secret []byte
}

// NewValidator returns a Validator bound to the shared webhook secret.
func NewValidator(secret string) (*Validator, error) {
	if secret == "" {
		return nil, fmt.Errorf("webhook: secret must not be empty")
	}
	return &Validator{secret: []byte(secret)}, nil
}

// Validate checks the raw request body against the supplied signature header.
//
// The comparison is constant time: a byte-wise early return would let an
// attacker recover a valid signature one nibble at a time.
func (v *Validator) Validate(signature string, body []byte) error {
	if signature == "" {
		return ErrMissingSignature
	}
	if !strings.HasPrefix(signature, signaturePrefix) {
		return ErrMalformedSignature
	}

	provided, err := hex.DecodeString(strings.TrimPrefix(signature, signaturePrefix))
	if err != nil {
		return ErrMalformedSignature
	}
	if len(provided) != sha256.Size {
		return ErrMalformedSignature
	}

	if !hmac.Equal(provided, v.sign(body)) {
		return ErrSignatureMismatch
	}
	return nil
}

// Sign produces the header value GitHub would send for this body. It backs the
// test suite and the seed script's signing helper.
func (v *Validator) Sign(body []byte) string {
	return signaturePrefix + hex.EncodeToString(v.sign(body))
}

func (v *Validator) sign(body []byte) []byte {
	mac := hmac.New(sha256.New, v.secret)
	mac.Write(body)
	return mac.Sum(nil)
}
