// Package store provides the gateway's read-only access to the users table.
//
// This is the gateway's only database dependency and it is used solely to
// authenticate logins; all analysis state lives behind the orchestrator.
package store

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"golang.org/x/crypto/bcrypt"
)

// ErrInvalidCredentials is returned for both unknown accounts and bad
// passwords so callers cannot distinguish the two.
var ErrInvalidCredentials = errors.New("store: invalid credentials")

// decoyHash is a valid bcrypt digest of a value nobody can supply. When an
// email is not found we verify against it anyway, so a missing account costs
// the same wall-clock time as a wrong password and the endpoint cannot be used
// to enumerate registered users.
const decoyHash = "$2a$12$C6UzMDM.H6dfI/f/IKcEe.7KcRZ4T2Ekc8FQxYy1SPjbXPvC8Kjqu"

// User is an authenticated principal.
type User struct {
	ID    string
	Email string
}

// UserStore authenticates users against Postgres.
type UserStore struct {
	pool *pgxpool.Pool
}

// NewUserStore opens a connection pool against the supplied DSN.
func NewUserStore(ctx context.Context, dsn string) (*UserStore, error) {
	cfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		return nil, fmt.Errorf("store: parse dsn: %w", err)
	}
	cfg.MaxConns = 8
	cfg.MinConns = 1
	cfg.MaxConnLifetime = 30 * time.Minute
	cfg.MaxConnIdleTime = 5 * time.Minute
	cfg.HealthCheckPeriod = 30 * time.Second

	pool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		return nil, fmt.Errorf("store: create pool: %w", err)
	}
	return &UserStore{pool: pool}, nil
}

// Authenticate verifies an email/password pair.
func (s *UserStore) Authenticate(ctx context.Context, email, password string) (User, error) {
	normalised := strings.ToLower(strings.TrimSpace(email))

	var (
		id   string
		hash string
	)
	err := s.pool.QueryRow(ctx,
		`SELECT id::text, password_hash FROM users WHERE lower(email) = $1`,
		normalised,
	).Scan(&id, &hash)

	switch {
	case errors.Is(err, pgx.ErrNoRows):
		// Burn the same CPU as a real comparison before failing.
		_ = bcrypt.CompareHashAndPassword([]byte(decoyHash), []byte(password))
		return User{}, ErrInvalidCredentials
	case err != nil:
		return User{}, fmt.Errorf("store: lookup user: %w", err)
	}

	if err := bcrypt.CompareHashAndPassword([]byte(hash), []byte(password)); err != nil {
		return User{}, ErrInvalidCredentials
	}

	return User{ID: id, Email: normalised}, nil
}

// Ping verifies database connectivity for the health endpoint.
func (s *UserStore) Ping(ctx context.Context) error {
	if err := s.pool.Ping(ctx); err != nil {
		return fmt.Errorf("store: ping: %w", err)
	}
	return nil
}

// Close drains the pool.
func (s *UserStore) Close() { s.pool.Close() }
