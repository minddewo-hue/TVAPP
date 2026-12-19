'use strict';

const assert = require('node:assert/strict');
const {
  ageOn,
  gradeOn,
  ageBandFor,
  normalizeConfig,
  resolveProfileAge
} = require('../server/src/smart');

const at = new Date(2026, 11, 15);

assert.equal(ageOn('2017-06-15', at), 9);
assert.equal(ageOn('2017-12-15', at), 9);
assert.equal(ageOn('2016-12-16', at), 9);
assert.equal(ageOn('2015-06-15', at), 11);
assert.equal(ageOn('2013-06-15', at), 13);
assert.equal(ageOn('2026-02-30', at), null);

assert.equal(gradeOn('2017-06-15', at), '四年级');
assert.equal(gradeOn('2017-10-01', at), '三年级');
assert.equal(gradeOn('2017-12-15', at), '三年级');
assert.equal(gradeOn('2015-06-15', at), '六年级');
assert.equal(gradeOn('2013-06-15', at), '初二');
assert.equal(gradeOn('bad', at), '');

assert.equal(ageBandFor(2).id, 'toddler');
assert.equal(ageBandFor(5).id, 'preschool');
assert.equal(ageBandFor(9).id, 'lowerPrimary');
assert.equal(ageBandFor(11).id, 'upperPrimary');
assert.equal(ageBandFor(14).id, 'teen');

const auto = resolveProfileAge({
  birthDate: '2017-10-01',
  autoAge: true,
  autoGrade: true,
  ageMin: 8,
  ageMax: 9,
  grade: '三年级'
}, at);
assert.equal(auto.age, 9);
assert.equal(auto.ageMin, 8);
assert.equal(auto.ageMax, 10);
assert.equal(auto.grade, '三年级');
assert.equal(auto.ageBand, 'lowerPrimary');
assert.equal(auto.ageBandLabel, '小学低年级');

const manual = resolveProfileAge({
  birthDate: '2017-10-01',
  autoAge: false,
  autoGrade: false,
  ageMin: 7,
  ageMax: 8,
  grade: '二年级'
}, at);
assert.equal(manual.age, 9);
assert.equal(manual.ageMin, 7);
assert.equal(manual.ageMax, 8);
assert.equal(manual.grade, '二年级');

const ageOnly = resolveProfileAge({
  birthDate: '',
  autoAge: true,
  autoGrade: false,
  age: 9,
  ageMin: 8,
  ageMax: 10,
  grade: ''
}, at);
assert.equal(ageOnly.age, 9);
assert.equal(ageOnly.ageMin, 8);
assert.equal(ageOnly.ageMax, 10);
assert.equal(ageOnly.grade, '');
assert.equal(ageOnly.ageBand, 'lowerPrimary');

const config = normalizeConfig({
  profile: {
    birthDate: '2017-10-01',
    autoAge: true,
    autoGrade: true,
    ageMin: 8,
    ageMax: 9,
    grade: '三年级'
  }
});
assert.equal(config.profile.age, 9);
assert.equal(config.profile.ageMin, 8);
assert.equal(config.profile.ageMax, 10);
assert.equal(config.profile.grade, '三年级');

console.log('age-band-smoke: ok');
