//! What a chat message can carry besides text: HTML artifacts, attachments, inline images, reply
//! references and skills. Messages themselves are stored by `crate::store`.

pub(crate) mod artifacts;
pub(crate) mod attachments;
pub(crate) mod inline_images;
pub(crate) mod replies;
pub(crate) mod skills;
