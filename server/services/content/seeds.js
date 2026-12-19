'use strict';

/**
 * Curated starter seeds for a 9-year-old boy transitioning from gaming clips & short videos
 * into creative logic, science experiments, engineering, history, nature, and English.
 */
const YOUTUBE_SEEDS = [
  { handle: 'MarkRober', name: 'Mark Rober (硬核科学工程)', topic: '科学实验室' },
  { handle: 'Kurzgesagt', name: 'Kurzgesagt (宇宙与科学动画)', topic: '宇宙与地球' },
  { handle: 'SciShowKids', name: 'SciShow Kids (趣味英语科普)', topic: '英语大冒险' },
  { handle: 'CrashCourseKids', name: 'Crash Course Kids (科学思维)', topic: '科学实验室' },
  { handle: 'TEDEd', name: 'TED-Ed (思维谜题与历史)', topic: '逻辑与造物' },
  { handle: 'BBCEarth', name: 'BBC Earth (自然纪录片)', topic: '宇宙与地球' },
  { handle: 'NASA', name: 'NASA (航天探索)', topic: '宇宙与地球' },
  { handle: 'NatGeo', name: 'National Geographic (地理探索)', topic: '历史与地理' }
];

const BILIBILI_SEEDS = [
  { uid: '946974', name: '影视飓风 (科技与影像原理)', topic: '科学实验室' },
  { uid: '20259914', name: '毕导 (趣味科学实验)', topic: '科学实验室' },
  { uid: '488978908', name: '无穷小亮的科普日常 (自然生物)', topic: '宇宙与地球' },
  { uid: '163637592', name: '李永乐老师 (趣味数学与物理)', topic: '逻辑与造物' },
  { uid: '7584632', name: '央视纪录 (精品纪录片)', topic: '历史与地理' }
];

const GAME_BRIDGE_QUERIES = [
  'Scratch 编程做小游戏 教程',
  '我的世界 红石电路 原理 科普',
  '物理沙盒 造桥 力学原理 科普',
  '坎巴拉太空计划 火箭原理 科普',
  '乐高 机械齿轮 原理 制作',
  '小学生 逻辑思维 推理谜题 动画'
];

const ICEBREAK_QUERIES = [
  '高分儿童侦探推理动画',
  '恐龙动物奇观动画',
  '神奇魔术背后的科学原理',
  '乐高机械创意机关搭建',
  '动物世界搞笑奇趣瞬间',
  '创意手工纸飞机折纸'
];

module.exports = {
  YOUTUBE_SEEDS,
  BILIBILI_SEEDS,
  GAME_BRIDGE_QUERIES,
  ICEBREAK_QUERIES
};
