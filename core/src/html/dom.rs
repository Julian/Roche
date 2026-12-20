use std::{borrow::Cow, cell::RefCell};

use html5ever::{
    Attribute, LocalName, Namespace, ParseOpts, QualName,
    interface::tree_builder::{ElemName, ElementFlags, NodeOrText, QuirksMode, TreeSink},
    parse_document, parse_fragment,
    tendril::{StrTendril, TendrilSink},
};

use super::policy::{is_block_or_break_tag, is_void_tag};
use crate::html_escape::push_escaped_html;

const HTML_NAMESPACE: &str = "http://www.w3.org/1999/xhtml";

/// Maximum materialized DOM nesting depth so pathological deeply nested HTML cannot overflow the
/// call stack during recursive traversal or `Drop`.
const MAX_DOM_DEPTH: usize = 256;

/// Parsed HTML5 DOM node owned outside the `html5ever` arena.
#[derive(Debug, Clone)]
pub enum DomNode {
    Element(DomElement),
    /// Decoded Unicode text node (escaped automatically during HTML serialization).
    Text(String),
    /// Internally generated trusted HTML/MathML fragment (e.g., from `crate::math`).
    TrustedRawHtml(String),
}

/// Parsed HTML5 element node with lowercase local tag name and decoded attribute values.
#[derive(Debug, Clone)]
pub struct DomElement {
    pub tag: String,
    pub attrs: Vec<(String, String)>,
    pub children: Vec<DomNode>,
}

impl DomElement {
    #[must_use]
    pub fn attr(&self, name: &str) -> Option<&str> {
        self.attrs.iter().find_map(|(k, v)| k.eq_ignore_ascii_case(name).then_some(v.as_str()))
    }

    #[must_use]
    pub(crate) fn has_attr(&self, name: &str) -> bool {
        self.attrs.iter().any(|(k, _)| k.eq_ignore_ascii_case(name))
    }

    pub(crate) fn remove_attrs(&mut self, names: &[&str]) {
        self.attrs.retain(|(k, _)| !names.iter().any(|n| k.eq_ignore_ascii_case(n)));
    }

    pub fn set_attr(&mut self, name: &str, value: String) {
        if let Some((_, existing)) =
            self.attrs.iter_mut().find(|(k, _)| k.eq_ignore_ascii_case(name))
        {
            *existing = value;
        } else {
            self.attrs.push((name.to_owned(), value));
        }
    }

    /// Concatenates all descendant `DomNode::Text` segments (without escaping).
    #[must_use]
    pub fn plain_text(&self) -> String {
        self.plain_text_skipping(&[])
    }

    /// Concatenates all descendant `DomNode::Text` segments (without escaping), skipping any
    /// subtrees rooted at tags in `skip_tags`.
    #[must_use]
    pub fn plain_text_skipping(&self, skip_tags: &[&str]) -> String {
        let mut out = String::new();
        collect_plain_text_skipping(&self.children, skip_tags, &mut out);
        out
    }
}

/// Full HTML5 document tree parsed in a single `html5ever` pass.
#[derive(Debug, Clone)]
pub struct ParsedHtmlDocument {
    pub nodes: Vec<DomNode>,
}

impl ParsedHtmlDocument {
    /// Extracts the children of the document's `<body>` element (falling back to non-`<head>`
    /// children when no explicit `<body>` exists).
    #[must_use]
    pub(super) fn into_body_children(mut self) -> Vec<DomNode> {
        if let Some(body) = take_first_element(&mut self.nodes, "body") {
            return body.children;
        }
        if let Some(html) = take_first_element(&mut self.nodes, "html") {
            return html
                .children
                .into_iter()
                .filter(|node| !matches!(node, DomNode::Element(el) if el.tag == "head"))
                .collect();
        }
        self.nodes
    }
}

fn take_first_element(nodes: &mut Vec<DomNode>, tag: &str) -> Option<DomElement> {
    let mut idx = 0;
    while idx < nodes.len() {
        let is_match = matches!(&nodes[idx], DomNode::Element(el) if el.tag == tag);
        if is_match {
            if let DomNode::Element(el) = nodes.remove(idx) {
                return Some(el);
            }
            return None;
        }
        if let DomNode::Element(el) = &mut nodes[idx]
            && let Some(found) = take_first_element(&mut el.children, tag)
        {
            return Some(found);
        }
        idx += 1;
    }
    None
}

fn collect_plain_text_skipping(nodes: &[DomNode], skip_tags: &[&str], out: &mut String) {
    for node in nodes {
        match node {
            DomNode::Text(t) => out.push_str(t),
            DomNode::TrustedRawHtml(_) => {}
            DomNode::Element(el) => {
                if !skip_tags.contains(&el.tag.as_str()) {
                    collect_plain_text_skipping(&el.children, skip_tags, out);
                }
            }
        }
    }
}

/// Parses a complete HTML5 document in a single pass via `html5ever`.
#[must_use]
pub fn parse_html_document(raw_html: &str) -> ParsedHtmlDocument {
    let nodes = parse_document(HtmlDomSink::new(), ParseOpts::default()).one(raw_html);
    ParsedHtmlDocument { nodes }
}

/// Parses an HTML5 body fragment (context `<body>`) in a single pass via `html5ever`.
#[must_use]
pub(crate) fn parse_html_fragment(raw_html: &str) -> Vec<DomNode> {
    let context = QualName::new(None, Namespace::from(HTML_NAMESPACE), LocalName::from("body"));
    let mut doc_children =
        parse_fragment(HtmlDomSink::new(), ParseOpts::default(), context, Vec::new(), false)
            .one(raw_html);
    // `html5ever::parse_fragment` wraps parsed nodes inside a synthetic root `<html>` element.
    if doc_children.len() == 1
        && matches!(&doc_children[0], DomNode::Element(el) if el.tag == "html")
        && let Some(DomNode::Element(root_html)) = doc_children.pop()
    {
        return root_html.children;
    }
    doc_children
}

/// Walks every element in `nodes` in document order, skipping subtrees rooted at any tag in
/// `skip_tags`. Return `false` from `visit` to stop traversal early.
pub fn walk_elements<F>(nodes: &[DomNode], skip_tags: &[&str], visit: &mut F) -> bool
where
    F: FnMut(&DomElement) -> bool,
{
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if skip_tags.contains(&el.tag.as_str()) {
            continue;
        }
        if !visit(el) {
            return false;
        }
        if !walk_elements(&el.children, skip_tags, visit) {
            return false;
        }
    }
    true
}

/// Returns `true` when decoded text contains at least one non-whitespace Unicode scalar value.
#[must_use]
pub(crate) fn has_non_ws_text(text: &str) -> bool {
    text.chars().any(|c| !c.is_whitespace())
}

/// Serializes `DomNode`s back into HTML5 markup, escaping `DomNode::Text` and attribute values.
pub fn serialize_nodes(nodes: &[DomNode], out: &mut String) {
    for node in nodes {
        match node {
            DomNode::Text(text) => push_escaped_text(out, text),
            DomNode::TrustedRawHtml(raw) => out.push_str(raw),
            DomNode::Element(el) => {
                out.push('<');
                out.push_str(&el.tag);
                for (k, v) in &el.attrs {
                    out.push(' ');
                    out.push_str(k);
                    out.push_str("=\"");
                    push_escaped_html(out, v);
                    out.push('"');
                }
                out.push('>');
                if !(is_void_tag(&el.tag) && el.children.is_empty()) {
                    serialize_nodes(&el.children, out);
                    out.push_str("</");
                    out.push_str(&el.tag);
                    out.push('>');
                }
            }
        }
    }
}

fn push_escaped_text(out: &mut String, text: &str) {
    for ch in text.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            other => out.push(other),
        }
    }
}

/// Extracts the plain text of the first non-empty `<p>` element in `nodes`, inserting spaces at
/// `<br>` and nested block boundaries.
#[must_use]
pub(super) fn extract_first_paragraph_from_nodes(nodes: &[DomNode]) -> Option<String> {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "p" {
            let mut buf = String::new();
            collect_paragraph_text(&el.children, &mut buf);
            let trimmed = buf.trim();
            if !trimmed.is_empty() {
                return Some(trimmed.to_owned());
            }
            continue;
        }
        if let Some(found) = extract_first_paragraph_from_nodes(&el.children) {
            return Some(found);
        }
    }
    None
}

fn collect_paragraph_text(nodes: &[DomNode], buf: &mut String) {
    for node in nodes {
        match node {
            DomNode::Text(t) => buf.push_str(t),
            DomNode::TrustedRawHtml(_) => {}
            DomNode::Element(el) => {
                if is_block_or_break_tag(&el.tag) {
                    buf.push(' ');
                }
                collect_paragraph_text(&el.children, buf);
            }
        }
    }
}

/// Extracts whitespace-normalized plain text from parsed DOM nodes, skipping subtrees rooted at
/// tags in `skip_tags` and inserting spaces across `<br>` and block-element boundaries.
#[must_use]
pub(super) fn extract_plain_text(nodes: &[DomNode], skip_tags: &[&str]) -> String {
    let mut state = ExcerptCollector {
        collapsed: String::new(),
        target_scan_chars: usize::MAX,
        collected_chars: 0,
        pending_space: false,
    };
    state.walk(nodes, skip_tags);
    state.collapsed
}

/// Extracts a whitespace-collapsed plain-text excerpt of at most `max_chars` characters directly
/// from parsed DOM nodes.
#[must_use]
pub(crate) fn extract_plain_text_excerpt(nodes: &[DomNode], max_chars: usize) -> String {
    extract_plain_text_excerpt_skipping(nodes, max_chars, &[])
}

/// Extracts a whitespace-collapsed plain-text excerpt of at most `max_chars` characters directly
/// from parsed DOM nodes while skipping subtrees rooted at any tag in `skip_tags`.
#[must_use]
pub(super) fn extract_plain_text_excerpt_skipping(
    nodes: &[DomNode],
    max_chars: usize,
    skip_tags: &[&str],
) -> String {
    if max_chars == 0 {
        return String::new();
    }
    let mut state = ExcerptCollector {
        collapsed: String::new(),
        target_scan_chars: max_chars.saturating_add(96),
        collected_chars: 0,
        pending_space: false,
    };
    state.walk(nodes, skip_tags);
    truncate_excerpt(&state.collapsed, max_chars)
}

/// Truncates a whitespace-collapsed string to at most `max_chars` characters with a trailing `…`,
/// preferring word boundaries in the final third of the budget.
#[must_use]
pub(crate) fn truncate_excerpt(collapsed: &str, max_chars: usize) -> String {
    let total_chars = collapsed.chars().count();
    if total_chars <= max_chars {
        return collapsed.to_owned();
    }
    if max_chars <= 1 {
        return "…".to_owned();
    }
    let budget = max_chars - 1;
    let prefix: String = collapsed.chars().take(budget).collect();
    if let Some(last_space) = prefix.rfind(' ')
        && prefix[..last_space].chars().count() >= budget * 2 / 3
    {
        format!("{}…", prefix[..last_space].trim_end())
    } else {
        format!("{}…", prefix.trim_end())
    }
}

struct ExcerptCollector {
    collapsed: String,
    target_scan_chars: usize,
    collected_chars: usize,
    pending_space: bool,
}

impl ExcerptCollector {
    fn walk(&mut self, nodes: &[DomNode], skip_tags: &[&str]) {
        for node in nodes {
            if self.collected_chars >= self.target_scan_chars {
                return;
            }
            match node {
                DomNode::Text(text) => {
                    self.push_segment(text);
                }
                DomNode::TrustedRawHtml(_) => {}
                DomNode::Element(el) => {
                    if skip_tags.contains(&el.tag.as_str()) {
                        continue;
                    }
                    let is_break = is_block_or_break_tag(&el.tag);
                    if is_break && !self.collapsed.is_empty() {
                        self.pending_space = true;
                    }
                    self.walk(&el.children, skip_tags);
                    if is_break && !self.collapsed.is_empty() {
                        self.pending_space = true;
                    }
                }
            }
        }
    }

    fn push_segment(&mut self, segment: &str) {
        if segment.is_empty() {
            return;
        }
        let starts_ws = segment.chars().next().is_some_and(char::is_whitespace);
        let ends_ws = segment.chars().last().is_some_and(char::is_whitespace);

        for (idx, word) in segment.split_whitespace().enumerate() {
            if !self.collapsed.is_empty() && (idx > 0 || self.pending_space || starts_ws) {
                self.collapsed.push(' ');
                self.collected_chars = self.collected_chars.saturating_add(1);
            }
            self.collapsed.push_str(word);
            self.collected_chars = self.collected_chars.saturating_add(word.chars().count());
            self.pending_space = false;
        }
        if ends_ws && !self.collapsed.is_empty() {
            self.pending_space = true;
        }
    }
}

#[derive(Debug)]
struct ElemNameOwned(QualName);

impl ElemName for ElemNameOwned {
    fn ns(&self) -> &Namespace {
        &self.0.ns
    }

    fn local_name(&self) -> &LocalName {
        &self.0.local
    }
}

enum ArenaNodeKind {
    Document,
    Element {
        name: QualName,
        attrs: Vec<(String, String)>,
        template_contents: Option<usize>,
        mathml_annotation_xml_integration_point: bool,
    },
    Text(String),
    Ignored,
}

struct ArenaNode {
    parent: Option<usize>,
    prev_sibling: Option<usize>,
    next_sibling: Option<usize>,
    first_child: Option<usize>,
    last_child: Option<usize>,
    kind: ArenaNodeKind,
}

impl ArenaNode {
    const fn new(kind: ArenaNodeKind) -> Self {
        Self {
            parent: None,
            prev_sibling: None,
            next_sibling: None,
            first_child: None,
            last_child: None,
            kind,
        }
    }
}

struct HtmlDomSink {
    nodes: RefCell<Vec<ArenaNode>>,
}

impl HtmlDomSink {
    fn new() -> Self {
        Self { nodes: RefCell::new(vec![ArenaNode::new(ArenaNodeKind::Document)]) }
    }

    fn detach_node(nodes: &mut [ArenaNode], target: usize) {
        let Some(node) = nodes.get_mut(target) else {
            return;
        };
        let Some(old_parent) = node.parent.take() else {
            return;
        };
        let prev = node.prev_sibling.take();
        let next = node.next_sibling.take();

        if let Some(prev_id) = prev {
            if let Some(prev_node) = nodes.get_mut(prev_id) {
                prev_node.next_sibling = next;
            }
        } else if let Some(parent_node) = nodes.get_mut(old_parent) {
            parent_node.first_child = next;
        }

        if let Some(next_id) = next {
            if let Some(next_node) = nodes.get_mut(next_id) {
                next_node.prev_sibling = prev;
            }
        } else if let Some(parent_node) = nodes.get_mut(old_parent) {
            parent_node.last_child = prev;
        }
    }

    fn append_node_inner(nodes: &mut [ArenaNode], parent_id: usize, child_id: usize) {
        if child_id == parent_id || child_id >= nodes.len() || parent_id >= nodes.len() {
            return;
        }
        Self::detach_node(nodes, child_id);
        let old_last = nodes.get(parent_id).and_then(|parent| parent.last_child);
        if let Some(child_node) = nodes.get_mut(child_id) {
            child_node.parent = Some(parent_id);
            child_node.prev_sibling = old_last;
            child_node.next_sibling = None;
        }
        if let Some(last_id) = old_last {
            if let Some(last_node) = nodes.get_mut(last_id) {
                last_node.next_sibling = Some(child_id);
            }
        } else if let Some(parent_node) = nodes.get_mut(parent_id) {
            parent_node.first_child = Some(child_id);
        }
        if let Some(parent_node) = nodes.get_mut(parent_id) {
            parent_node.last_child = Some(child_id);
        }
    }

    fn insert_before_inner(
        nodes: &mut [ArenaNode],
        parent_id: usize,
        sibling_id: usize,
        child_id: usize,
    ) {
        if child_id == sibling_id
            || child_id == parent_id
            || child_id >= nodes.len()
            || sibling_id >= nodes.len()
            || parent_id >= nodes.len()
        {
            return;
        }
        Self::detach_node(nodes, child_id);
        if nodes.get(sibling_id).and_then(|s| s.parent) != Some(parent_id) {
            return;
        }
        let old_prev = nodes.get(sibling_id).and_then(|s| s.prev_sibling);
        if let Some(child_node) = nodes.get_mut(child_id) {
            child_node.parent = Some(parent_id);
            child_node.prev_sibling = old_prev;
            child_node.next_sibling = Some(sibling_id);
        }
        if let Some(sibling_node) = nodes.get_mut(sibling_id) {
            sibling_node.prev_sibling = Some(child_id);
        }
        if let Some(prev_id) = old_prev {
            if let Some(prev_node) = nodes.get_mut(prev_id) {
                prev_node.next_sibling = Some(child_id);
            }
        } else if let Some(parent_node) = nodes.get_mut(parent_id) {
            parent_node.first_child = Some(child_id);
        }
    }

    fn materialize_children(
        nodes: &mut [ArenaNode],
        parent_id: usize,
        depth: usize,
    ) -> Vec<DomNode> {
        if depth >= MAX_DOM_DEPTH {
            return Vec::new();
        }
        let mut cursor = nodes.get_mut(parent_id).and_then(|node| {
            node.last_child = None;
            node.first_child.take()
        });
        let mut out = Vec::new();
        while let Some(child_id) = cursor {
            let Some(child) = nodes.get_mut(child_id) else {
                break;
            };
            cursor = child.next_sibling.take();
            child.prev_sibling = None;
            child.parent = None;
            let kind = std::mem::replace(&mut child.kind, ArenaNodeKind::Ignored);
            match kind {
                ArenaNodeKind::Element { name, attrs, .. } => {
                    let children = Self::materialize_children(nodes, child_id, depth + 1);
                    out.push(DomNode::Element(DomElement {
                        tag: str::to_ascii_lowercase(&name.local),
                        attrs,
                        children,
                    }));
                }
                ArenaNodeKind::Text(text) => {
                    if let Some(DomNode::Text(prev)) = out.last_mut() {
                        prev.push_str(&text);
                    } else if !text.is_empty() {
                        out.push(DomNode::Text(text));
                    }
                }
                ArenaNodeKind::Document | ArenaNodeKind::Ignored => {}
            }
        }
        out
    }
}

impl TreeSink for HtmlDomSink {
    type Handle = usize;
    type Output = Vec<DomNode>;
    type ElemName<'a> = ElemNameOwned;

    fn finish(self) -> Self::Output {
        let mut nodes = self.nodes.into_inner();
        Self::materialize_children(&mut nodes, 0, 0)
    }

    fn parse_error(&self, _msg: Cow<'static, str>) {}

    fn get_document(&self) -> Self::Handle {
        0
    }

    fn elem_name<'a>(&'a self, target: &'a Self::Handle) -> Self::ElemName<'a> {
        let nodes = self.nodes.borrow();
        if let Some(ArenaNode { kind: ArenaNodeKind::Element { name, .. }, .. }) =
            nodes.get(*target)
        {
            ElemNameOwned(name.clone())
        } else {
            ElemNameOwned(QualName::new(None, Namespace::default(), LocalName::default()))
        }
    }

    fn create_element(
        &self,
        name: QualName,
        attrs: Vec<Attribute>,
        flags: ElementFlags,
    ) -> Self::Handle {
        let mut nodes = self.nodes.borrow_mut();
        let template_contents = flags.template.then(|| {
            let tpl_id = nodes.len();
            nodes.push(ArenaNode::new(ArenaNodeKind::Document));
            tpl_id
        });
        let id = nodes.len();
        let owned_attrs = attrs
            .into_iter()
            .map(|attr| (str::to_ascii_lowercase(&attr.name.local), attr.value.to_string()))
            .collect();
        nodes.push(ArenaNode::new(ArenaNodeKind::Element {
            name,
            attrs: owned_attrs,
            template_contents,
            mathml_annotation_xml_integration_point: flags.mathml_annotation_xml_integration_point,
        }));
        id
    }

    fn create_comment(&self, _text: StrTendril) -> Self::Handle {
        let mut nodes = self.nodes.borrow_mut();
        let id = nodes.len();
        nodes.push(ArenaNode::new(ArenaNodeKind::Ignored));
        id
    }

    fn create_pi(&self, _target: StrTendril, _data: StrTendril) -> Self::Handle {
        let mut nodes = self.nodes.borrow_mut();
        let id = nodes.len();
        nodes.push(ArenaNode::new(ArenaNodeKind::Ignored));
        id
    }

    fn append(&self, parent: &Self::Handle, child: NodeOrText<Self::Handle>) {
        let mut nodes = self.nodes.borrow_mut();
        match child {
            NodeOrText::AppendNode(child_id) => {
                Self::append_node_inner(&mut nodes, *parent, child_id);
            }
            NodeOrText::AppendText(text) => {
                if let Some(last_child_id) = nodes.get(*parent).and_then(|p| p.last_child)
                    && let Some(ArenaNode { kind: ArenaNodeKind::Text(existing), .. }) =
                        nodes.get_mut(last_child_id)
                {
                    existing.push_str(&text);
                    return;
                }
                let text_id = nodes.len();
                nodes.push(ArenaNode::new(ArenaNodeKind::Text(text.to_string())));
                Self::append_node_inner(&mut nodes, *parent, text_id);
            }
        }
    }

    fn append_based_on_parent_node(
        &self,
        element: &Self::Handle,
        prev_element: &Self::Handle,
        child: NodeOrText<Self::Handle>,
    ) {
        let has_parent = self.nodes.borrow().get(*element).is_some_and(|n| n.parent.is_some());
        if has_parent {
            self.append_before_sibling(element, child);
        } else {
            self.append(prev_element, child);
        }
    }

    fn append_doctype_to_document(
        &self,
        _name: StrTendril,
        _public_id: StrTendril,
        _system_id: StrTendril,
    ) {
    }

    fn get_template_contents(&self, target: &Self::Handle) -> Self::Handle {
        self.nodes
            .borrow()
            .get(*target)
            .and_then(|node| match node.kind {
                ArenaNodeKind::Element { template_contents, .. } => template_contents,
                _ => None,
            })
            .unwrap_or(*target)
    }

    fn same_node(&self, x: &Self::Handle, y: &Self::Handle) -> bool {
        x == y
    }

    fn set_quirks_mode(&self, _mode: QuirksMode) {}

    fn append_before_sibling(&self, sibling: &Self::Handle, new_node: NodeOrText<Self::Handle>) {
        let mut nodes = self.nodes.borrow_mut();
        let Some(parent_id) = nodes.get(*sibling).and_then(|node| node.parent) else {
            return;
        };
        match new_node {
            NodeOrText::AppendText(text) => {
                if let Some(prev_id) = nodes.get(*sibling).and_then(|s| s.prev_sibling)
                    && let Some(ArenaNode { kind: ArenaNodeKind::Text(prev_text), .. }) =
                        nodes.get_mut(prev_id)
                {
                    prev_text.push_str(&text);
                    return;
                }
                let text_id = nodes.len();
                nodes.push(ArenaNode::new(ArenaNodeKind::Text(text.to_string())));
                Self::insert_before_inner(&mut nodes, parent_id, *sibling, text_id);
            }
            NodeOrText::AppendNode(child_id) => {
                Self::insert_before_inner(&mut nodes, parent_id, *sibling, child_id);
            }
        }
    }

    fn add_attrs_if_missing(&self, target: &Self::Handle, attrs: Vec<Attribute>) {
        let mut nodes = self.nodes.borrow_mut();
        let Some(ArenaNode { kind: ArenaNodeKind::Element { attrs: existing, .. }, .. }) =
            nodes.get_mut(*target)
        else {
            return;
        };
        for attr in attrs {
            let name = str::to_ascii_lowercase(&attr.name.local);
            if !existing.iter().any(|(k, _)| k.eq_ignore_ascii_case(&name)) {
                existing.push((name, attr.value.to_string()));
            }
        }
    }

    fn remove_from_parent(&self, target: &Self::Handle) {
        let mut nodes = self.nodes.borrow_mut();
        Self::detach_node(&mut nodes, *target);
    }

    fn reparent_children(&self, node: &Self::Handle, new_parent: &Self::Handle) {
        if *node == *new_parent {
            return;
        }
        let mut nodes = self.nodes.borrow_mut();
        if *node >= nodes.len() || *new_parent >= nodes.len() {
            return;
        }
        let (first_child, last_child) = nodes
            .get_mut(*node)
            .map_or((None, None), |src| (src.first_child.take(), src.last_child.take()));
        let (Some(first_id), Some(last_id)) = (first_child, last_child) else {
            return;
        };

        let mut cursor = Some(first_id);
        while let Some(child_id) = cursor {
            let Some(child_node) = nodes.get_mut(child_id) else {
                break;
            };
            child_node.parent = Some(*new_parent);
            cursor = child_node.next_sibling;
        }

        let old_last = nodes.get(*new_parent).and_then(|dst| dst.last_child);
        if let Some(first_node) = nodes.get_mut(first_id) {
            first_node.prev_sibling = old_last;
        }
        if let Some(last_node) = nodes.get_mut(last_id) {
            last_node.next_sibling = None;
        }
        if let Some(tail_id) = old_last {
            if let Some(tail_node) = nodes.get_mut(tail_id) {
                tail_node.next_sibling = Some(first_id);
            }
        } else if let Some(dst_node) = nodes.get_mut(*new_parent) {
            dst_node.first_child = Some(first_id);
        }
        if let Some(dst_node) = nodes.get_mut(*new_parent) {
            dst_node.last_child = Some(last_id);
        }
    }

    fn is_mathml_annotation_xml_integration_point(&self, handle: &Self::Handle) -> bool {
        self.nodes.borrow().get(*handle).is_some_and(|node| {
            matches!(
                node.kind,
                ArenaNodeKind::Element { mathml_annotation_xml_integration_point: true, .. }
            )
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn handles_deeply_nested_html_without_stack_overflow() {
        let depth = 1_000;
        let mut html = String::with_capacity(depth * 11 + 16);
        for _ in 0..depth {
            html.push_str("<div>");
        }
        html.push_str("deep");
        for _ in 0..depth {
            html.push_str("</div>");
        }
        let doc = parse_html_document(&html);
        let body = doc.into_body_children();
        let mut out = String::new();
        serialize_nodes(&body, &mut out);
        assert!(out.starts_with("<div>"));
        assert!(out.ends_with("</div>"));
    }

    #[test]
    fn template_contents_are_isolated_from_main_dom_tree() {
        let doc = parse_html_document(
            r#"<html><body><template><img src="https://evil.example/t.png"><p>Hidden</p></template><p>Visible</p></body></html>"#,
        );
        let body = doc.into_body_children();
        let excerpt = extract_plain_text_excerpt(&body, 120);
        assert_eq!(excerpt, "Visible");
    }

    #[test]
    fn foster_parenting_preserves_order_and_scales_linearly() {
        // Small exact-order check: text and elements foster-parented before <table> preserve order.
        let small =
            parse_html_document("<table><p>one</p>two<p>three</p><tr><td>cell</td></tr></table>");
        let small_body = small.into_body_children();
        let mut small_html = String::new();
        serialize_nodes(&small_body, &mut small_html);
        assert_eq!(
            small_html,
            "<p>one</p>two<p>three</p><table><tbody><tr><td>cell</td></tr></tbody></table>"
        );

        // Large-N adversarial foster-parenting input must complete rapidly (O(N), not O(N^2)).
        let count = 50_000usize;
        let mut html = String::with_capacity(count * 8 + 32);
        html.push_str("<table>");
        for _ in 0..count {
            html.push_str("<p>x</p>");
        }
        html.push_str("<tr><td>end</td></tr></table>");

        let started = std::time::Instant::now();
        let doc = parse_html_document(&html);
        let body = doc.into_body_children();
        assert!(
            started.elapsed() < std::time::Duration::from_secs(5),
            "foster-parenting 50k siblings took {:?}",
            started.elapsed()
        );
        assert_eq!(body.len(), count + 1);
        assert!(matches!(body.last(), Some(DomNode::Element(el)) if el.tag == "table"));
    }

    #[test]
    fn adoption_agency_reparenting_preserves_formatted_siblings() {
        let nodes = parse_html_fragment("<b><p>a</b>b</p>");
        let mut out = String::new();
        serialize_nodes(&nodes, &mut out);
        assert_eq!(out, "<b></b><p><b>a</b>b</p>");
    }

    #[test]
    fn extract_plain_text_skips_ignored_tags_and_separates_blocks() {
        let doc = parse_html_document(
            "<p><em>Rust</em> &amp; Systems</p><script>evil()</script><div>Next<br>Line</div>",
        );
        assert_eq!(
            extract_plain_text(&doc.nodes, &["script", "style"]),
            "Rust & Systems Next Line"
        );
    }
}
