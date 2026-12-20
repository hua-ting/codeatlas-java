export const reasonLabels = {
  JAVA_DECLARATION: 'Java 声明已定位',
  DUPLICATE_DECLARATION: '同签名声明重复',
  EXTERNAL_DECLARATION: '声明位于快照之外',
  UNSUPPORTED_DECLARATION: '项目内声明尚未索引',
  SYMBOL_NOT_FOUND: '所需符号不可用',
  AMBIGUOUS_OVERLOAD: '重载选择存在歧义',
  UNSUPPORTED_SYNTAX: '解析器暂不支持',
  RESOLUTION_ERROR: '解析器未完成分析',
  SPRING_CANDIDATE: 'Spring 实现候选',
  MULTIPLE_BEAN_CANDIDATES: '多个 Bean 候选',
  NO_IMPLEMENTATION_CANDIDATE: '未找到实现候选',
  UNSUPPORTED_IMPLEMENTATION: '实现方法尚未支持',
  UNSUPPORTED_INJECTION: '注入方式尚未支持',
  LEGACY_UNCLASSIFIED: '旧快照未分类'
};
export function reasonCode(edge) { return edge.reasonCode || 'LEGACY_UNCLASSIFIED'; }
export function summarizeCalls(edges) {
  const calls = edges.filter(edge => edge.kind === 'CALLS');
  const sites = new Set(calls.map(edge => JSON.stringify([
    edge.source, edge.filePath, edge.callLine, edge.callColumn || 1, edge.callEndLine || edge.callLine, edge.expression
  ])));
  const reasons = new Map();
  calls.forEach(edge => {
    const code = reasonCode(edge);
    reasons.set(code, (reasons.get(code) || 0) + 1);
  });
  return { calls, siteCount: sites.size, reasons };
}
export function filterCalls(edges, code) {
  return edges.filter(edge => edge.kind === 'CALLS' && (!code || reasonCode(edge) === code));
}
