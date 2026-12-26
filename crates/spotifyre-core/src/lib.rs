//! Spotifyre engine core (spec §4): session · player · ads · connect · cache · state.
//!
//! One engine, embedded in-process (no daemon, no ports). The live Spotify
//! protocol is reached through the vendored librespot crates behind the
//! [`player::Player`] seam; everything in this crate that does not require a live
//! session is pure and unit-tested offline (spec §18).
#![forbid(unsafe_code)]

pub mod ads;
pub mod appversion;
pub mod auth;
pub mod config;
pub mod crypto;
pub mod endpoints;
pub mod engine;
pub mod error;
pub mod model;
pub mod player;
pub mod quality;
pub mod session;

#[cfg(feature = "playback")]
pub mod playback;

pub use error::{Error, Result};
