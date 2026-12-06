import { imageSkillBytes, taskSkillPackages } from '../../coding-agent-node/src/skill-distribution.js';

const options = { analysisFramework: true, professionalReports: { enabled: true } };
const packages = [
  ...taskSkillPackages(options),
  ...taskSkillPackages({ ...options, nativeTaskKind: 'INTERPRETATION_PLANNING' }),
];

for (const skill of packages) {
  for (const path of ['SKILL.md', ...skill.resources.map(resource => resource.path)]) {
    try {
      imageSkillBytes(skill, path);
    } catch (error) {
      throw new Error(`Cannot package bundled Skill ${skill.card.name}/${path}`, { cause: error });
    }
  }
}
console.log(`Verified ${packages.length} bundled Skill packages`);
