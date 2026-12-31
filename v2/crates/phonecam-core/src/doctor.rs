use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum CheckStatus {
    Ok,
    Warn,
    Fail,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct HealthCheck {
    pub area: String,
    pub status: CheckStatus,
    pub summary: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub fix: Option<String>,
}

impl HealthCheck {
    pub fn ok(area: impl Into<String>, summary: impl Into<String>) -> Self {
        Self {
            area: area.into(),
            status: CheckStatus::Ok,
            summary: summary.into(),
            fix: None,
        }
    }

    pub fn warn(
        area: impl Into<String>,
        summary: impl Into<String>,
        fix: impl Into<String>,
    ) -> Self {
        Self {
            area: area.into(),
            status: CheckStatus::Warn,
            summary: summary.into(),
            fix: Some(fix.into()),
        }
    }

    pub fn fail(
        area: impl Into<String>,
        summary: impl Into<String>,
        fix: impl Into<String>,
    ) -> Self {
        Self {
            area: area.into(),
            status: CheckStatus::Fail,
            summary: summary.into(),
            fix: Some(fix.into()),
        }
    }
}
